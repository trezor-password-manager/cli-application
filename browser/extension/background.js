// The extension's background: it talks to tpm2 (protocol.js) for the popup, keeps the pairing
// (an id and a token, nothing else), and fills a login into the top page of the tab it was asked
// for, only if that page is still on the site tpm2 gave it for.

import { api, connect, Tpm2Error } from "./protocol.js";

/** The pairing kept: { id, token }, or nothing. */
async function pairing() {
  return (await api.storage.local.get("pairing")).pairing ?? null;
}

/** "Firefox on Linux", as tpm2 shows it when asked to allow it, and in its list. */
function browserName() {
  const agent = navigator.userAgent;
  const browser = /Firefox\//.test(agent) ? "Firefox" : /Edg\//.test(agent) ? "Edge" : /Brave/.test(agent) ? "Brave" : /Chrome\//.test(agent) ? "Chrome" : "Browser";
  const os = /Windows/.test(agent) ? "Windows" : /Mac OS/.test(agent) ? "macOS" : /Linux/.test(agent) ? "Linux" : "";
  return os ? `${browser} on ${os}` : browser;
}

/** A connection that proved who it is; not paired (any more): Tpm2Error "unknown". */
async function authenticated() {
  const paired = await pairing();
  if (!paired) throw new Tpm2Error("unpaired", "Not paired with tpm2 yet");
  const connection = await connect();
  try {
    await connection.request("authenticate", paired);
    return connection;
  } catch (e) {
    connection.close();
    if (e.code === "unknown") await api.storage.local.remove("pairing"); // removed in tpm2: pair again
    throw e;
  }
}

async function using(open, use) {
  const connection = await open();
  try {
    return await use(connection);
  } finally {
    connection.close();
  }
}

/** The active tab's address, for the popup. */
async function tabUrl(tabId) {
  const tab = await api.tabs.get(tabId);
  if (!tab.url || !/^https?:/.test(tab.url)) throw new Tpm2Error("not-a-page", "Not a web page");
  return tab.url;
}

const actions = {
  /** Whether it's paired, tpm2 is there and a vault open. */
  async status() {
    if (!(await pairing())) return { paired: false };
    return using(authenticated, async (c) => ({ paired: true, ...(await c.request("status")) }));
  },

  /** Pairs with tpm2: it asks the user there. */
  async pair() {
    return using(connect, async (c) => {
      const answer = await c.request("associate", { name: browserName() });
      await api.storage.local.set({ pairing: { id: answer.id, token: answer.token } });
      return {};
    });
  },

  /** The logins for the tab's page: title and username, no secrets. */
  async logins({ tabId }) {
    const url = await tabUrl(tabId);
    return using(authenticated, async (c) => ({ url, logins: (await c.request("logins", { url })).logins }));
  },

  /** tpm2 copies a login's username or password to the clipboard itself: nothing comes back. */
  async copy({ id, what }) {
    return using(authenticated, async (c) => {
      await c.request("copy", { id, what });
      return {};
    });
  },

  /** The logins tpm2's search finds in the whole vault ([query] as in tpm2), the page's first. */
  async search({ tabId, query }) {
    const url = await tabUrl(tabId).catch(() => "");
    return using(authenticated, async (c) => ({ url, ...(await c.request("search", { query, url })) }));
  },

  /**
   * Fills login [id] into the tab's page (its top frame only), if it's still the page it was. A
   * page asking only for the username (the password on the next step, as Google does) gets the
   * [username] from the list, without asking tpm2 for the password: no Trezor for that step.
   */
  async fill({ tabId, id, url, username, forPage = true }) {
    const now = await tabUrl(tabId);
    const host = new URL(now).host;
    if (host !== new URL(url).host) throw new Tpm2Error("mismatch", "The page changed meanwhile");
    // Found by searching, for another site: tpm2 asks the user to add this one to its URLs first.
    if (!forPage) await using(authenticated, (c) => c.request("link", { id, url: now }));
    const [{ result: needs }] = await api.scripting.executeScript({ target: { tabId, frameIds: [0] }, func: pageNeeds, args: [host] });
    if (!needs.secret) {
      if (!needs.username || !username) return { filled: false, code: null };
      const [{ result }] = await api.scripting.executeScript({
        target: { tabId, frameIds: [0] },
        func: fillPage,
        args: [host, username, null, null],
      });
      // Used: first in the list on the next page, where the password is asked.
      if (result.filled) await using(authenticated, (c) => c.request("used", { id, url: now })).catch(() => {});
      return { ...result, code: null, usernameOnly: true };
    }
    const secret = await using(authenticated, (c) => c.request("secret", { id, url: now }));
    const [{ result }] = await api.scripting.executeScript({
      target: { tabId, frameIds: [0] },
      func: fillPage,
      args: [new URL(now).host, secret.username, secret.password, secret.code ?? null],
    });
    return { ...result, code: secret.code ?? null };
  },
};

/**
 * Where the toolbar button opens tpm2: the popup, or (the option, kept as `sidebar`) the browser's
 * sidebar, which stays open. Chrome opens its side panel itself; Firefox's button opens it here.
 */
async function applyPlace() {
  const { sidebar } = await api.storage.local.get("sidebar");
  await api.action.setPopup({ popup: sidebar ? "" : "popup.html" });
  if (api.sidePanel) await api.sidePanel.setPanelBehavior({ openPanelOnActionClick: !!sidebar });
}

// Without a popup (the sidebar chosen): Firefox's button opens the sidebar.
api.action.onClicked.addListener(() => {
  if (api.sidebarAction) api.sidebarAction.open();
});
api.storage.onChanged.addListener((changes) => {
  if ("sidebar" in changes) applyPlace();
});
applyPlace();

api.runtime.onMessage.addListener((message, sender, reply) => {
  // Only the extension's own popup asks.
  if (sender.id !== api.runtime.id || sender.tab) return false;
  const action = actions[message?.action];
  if (!action) return false;
  action(message).then(
    (result) => reply({ ok: true, ...result }),
    (e) => reply({ ok: false, code: e.code || "failed", error: e.message }),
  );
  return true; // the answer comes later
});

/**
 * In the page (its top frame): what it asks for. `secret`: a password field, or a 2FA code field
 * (both need tpm2's secret); `username`: a field for the username.
 */
function pageNeeds(host) {
  if (location.host !== host) return { secret: false, username: false };
  const visible = (el) => !!(el.offsetWidth || el.offsetHeight || el.getClientRects().length) && !el.disabled && !el.readOnly;
  const any = (selector) => [...document.querySelectorAll(selector)].some(visible);
  return {
    secret: any("input[type=password]") || any("input[autocomplete=one-time-code], input[name*=otp i], input[name*=code i]"),
    username: any("input[type=email], input[autocomplete=username], input[type=text], input[type=tel], input:not([type])"),
  };
}

/**
 * In the page (its top frame): the username and password typed into the login form's fields, as
 * if typed (sites built with frameworks see the change); the 2FA code into a one-time-code field
 * when there's no password field (the second step of a login). Nothing if the page left [host].
 */
function fillPage(host, username, password, code) {
  if (location.host !== host) return { filled: false };
  const visible = (el) => !!(el.offsetWidth || el.offsetHeight || el.getClientRects().length) && !el.disabled && !el.readOnly;
  const type = (el, value) => {
    el.focus();
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value").set.call(el, value);
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
  };
  const passwordField = password == null ? null : [...document.querySelectorAll("input[type=password]")].find(visible);
  if (!passwordField) {
    const codeField = [...document.querySelectorAll("input[autocomplete=one-time-code], input[name*=otp i], input[name*=code i]")].find(visible);
    if (code && codeField) {
      type(codeField, code);
      return { filled: true, codeFilled: true };
    }
    // A form asking for the username first (the password on the next step).
    const userField = [...document.querySelectorAll("input[type=email], input[autocomplete=username], input[type=text]")].find(visible);
    if (userField && username) {
      type(userField, username);
      return { filled: true };
    }
    return { filled: false };
  }
  const scope = passwordField.form ?? document;
  const candidates = [...scope.querySelectorAll("input[type=email], input[type=text], input[type=tel], input:not([type])")].filter(visible);
  // The username: the last text field before the password field.
  const userField = candidates.filter((el) => el.compareDocumentPosition(passwordField) & Node.DOCUMENT_POSITION_FOLLOWING).pop();
  if (userField && username) type(userField, username);
  type(passwordField, password);
  return { filled: true };
}
