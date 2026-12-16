// The popup: the current tab's logins from tpm2; a click fills one in. What it says, it asks the
// background for (background.js), which talks to tpm2.

import { api } from "./protocol.js";

const main = document.getElementById("main");
const where = document.getElementById("where");
const searchBox = document.getElementById("searchbox");
const search = document.getElementById("search");
const count = document.getElementById("count");
const note = document.getElementById("note");
const clear = document.getElementById("clear");
const place = document.getElementById("place");
/** In the sidebar (it stays open, and follows the tab shown) rather than the popup. */
const inSidebar = document.body.classList.contains("sidebar");
if (inSidebar) document.getElementById("place-text").textContent = "Open in the sidebar";

/** A line above the list: what the last action did (the list stays). */
function say(content, cls = "hint", ...more) {
  note.replaceChildren(...(content ? [text(content, cls)] : []), ...more);
}

const ask = (message) => api.runtime.sendMessage(message);

function show(...nodes) {
  main.replaceChildren(...nodes);
}

function text(content, cls = "") {
  const p = document.createElement("p");
  p.textContent = content;
  if (cls) p.className = cls;
  return p;
}

function button(label, onClick, cls = "") {
  const b = document.createElement("button");
  b.textContent = label;
  if (cls) b.className = cls;
  b.addEventListener("click", onClick);
  return b;
}

/** What a code from tpm2 (or the extension) means for the user. */
function explain(answer) {
  switch (answer.code) {
    case "not-running":
      return "tpm2 isn't running, or Browser extensions is off (tpm2: Tools › This computer). Is it installed? tpm2 browser install";
    case "locked": return "Open a vault in tpm2.";
    case "denied": return "Not allowed in tpm2.";
    case "cancelled": return "Not confirmed on the Trezor.";
    case "mismatch": return "That login isn't for this page.";
    case "not-a-page": return "Not a web page.";
    default: return answer.error || answer.code || "Something went wrong.";
  }
}

/**
 * The sidebar, or the popup again: the option, kept as `sidebar`. The sidebar is opened at once,
 * while the click counts (the browser opens it only then); it asks for its rights itself.
 */
async function setPlace() {
  if (place.checked) {
    const opened = api.sidebarAction ? api.sidebarAction.open() : api.sidePanel.open({ windowId: shownTab.windowId });
    await api.storage.local.set({ sidebar: true });
    await opened;
    if (!inSidebar) window.close();
  } else {
    await api.storage.local.set({ sidebar: false });
    if (inSidebar) {
      if (api.sidebarAction) api.sidebarAction.close();
      else window.close();
    }
  }
}

place.addEventListener("change", () => setPlace().catch((e) => say(e.message, "error")));

/** What the sidebar needs to follow the tabs: their address, and filling in on any site. */
const FOLLOW = { permissions: ["tabs"], origins: ["<all_urls>"] };

/** The tab shown (the sidebar follows it): its window opens the side panel without waiting. */
let shownTab = null;
const currentTab = async () => (shownTab = (await api.tabs.query({ active: true, currentWindow: true }))[0]);

async function start() {
  place.checked = !!(await api.storage.local.get("sidebar")).sidebar;
  let tab = await currentTab();
  const status = await ask({ action: "status" });
  if (!status.ok) return show(text(explain(status), "error"));
  if (!status.paired) {
    return show(
      text("Pair this browser with tpm2: tpm2 asks you to allow it."),
      button("Pair with tpm2", async (e) => {
        e.target.disabled = true;
        show(text("Allow it in tpm2…", "hint"));
        const paired = await ask({ action: "pair" });
        if (!paired.ok) return show(text(explain(paired), "error"));
        start();
      }),
    );
  }
  if (!status.open) return show(text(explain({ code: "locked" }), "error"));
  // The Trezor in use and the vault: Trezor “Black belt” · Personal.
  where.textContent = [status.device, status.vault].filter(Boolean).join(" · ");
  searchBox.hidden = false;
  search.focus();
  let shown = [];
  let asked = 0;
  // Empty: the logins for the page; otherwise tpm2's search over the whole vault.
  const list = async () => {
    const query = search.value.trim();
    const n = ++asked;
    const found = query ? await ask({ action: "search", tabId: tab.id, query }) : await ask({ action: "logins", tabId: tab.id });
    if (n !== asked) return; // typed on meanwhile
    count.textContent = "";
    if (!found.ok) return show(text(explain(found), found.code === "not-a-page" ? "hint" : "error"));
    shown = found.logins;
    const host = found.url ? new URL(found.url).host : "";
    if (!query) {
      if (shown.length === 0) return show(text(host ? `No login for ${host} in this vault. Search for one above.` : "Search for a login above.", "hint"));
    } else {
      count.textContent = `${shown.length}${found.more ? "+" : ""}`;
      if (shown.length === 0) return show(text("Nothing found.", "hint"));
    }
    // In groups: this very site's, then another part of its site's (partial), then (searching) other sites'.
    const group = (login) => (login.forPage === false ? "other" : login.exact === false ? "partial" : "exact");
    const heading = { exact: null, partial: "Partial matches", other: "Other sites" };
    const nodes = query ? [] : [text(`Logins for ${host}:`, "hint")];
    let last = "exact";
    for (const login of shown) {
      const g = group(login);
      if (g !== last && heading[g]) nodes.push(text(heading[g], "group"));
      last = g;
      nodes.push(row(login));
    }
    show(...nodes);

    /** One login, in a border: fill it in, and a line of buttons to copy. */
    function row(login) {
      const box = document.createElement("div");
      box.className = "row";
      // Another site's: filling it asks tpm2 to add this one.
      if (login.forPage === false) box.classList.add("elsewhere");
      const b = button("", () => fill(tab.id, login, found.url), "login");
      b.title = "Fill in";
      const title = document.createElement("b");
      title.textContent = login.title;
      // Colored as in tpm2: the title, the username, the URLs (every one, a line each).
      const who = document.createElement("span");
      who.className = login.username ? "username" : "none";
      who.textContent = login.username || "no username";
      const urls = login.urls ?? (login.url ? [login.url] : []);
      const sites = urls.length
        ? urls.map((u) => {
            const site = document.createElement("span");
            site.className = "site";
            site.textContent = u;
            return site;
          })
        : [Object.assign(document.createElement("span"), { className: "none", textContent: "no URL" })];
      b.replaceChildren(title, who, ...sites);
      const user = button("username", () => copy(login, "username"), "copy");
      user.title = "Copy the username";
      user.disabled = !login.username;
      const pass = button("password", () => copy(login, "password"), "copy");
      pass.title = "Copy the password (tpm2 copies it; a protected one asks the Trezor)";
      const actions = document.createElement("div");
      actions.className = "actions";
      const label = document.createElement("span");
      label.className = "hint";
      label.textContent = "Copy:";
      actions.append(label, user, pass);
      box.append(b, actions);
      return box;
    }
  };
  let timer;
  search.addEventListener("input", () => {
    clear.hidden = !search.value;
    clearTimeout(timer);
    timer = setTimeout(list, 200);
  });
  clear.addEventListener("click", () => {
    search.value = "";
    clear.hidden = true;
    search.focus();
    list();
  });
  // The sidebar stays: it follows the tab shown, and its page (once allowed to).
  if (inSidebar) {
    const again = async () => {
      tab = await currentTab();
      if (await api.permissions.contains(FOLLOW)) say("");
      list();
    };
    if (!(await api.permissions.contains(FOLLOW))) {
      say("To follow the tabs, the sidebar needs to see their address and fill in on any site.", "hint", button("Allow", async () => {
        if (await api.permissions.request(FOLLOW)) again();
      }));
    }
    api.tabs.onActivated.addListener(again);
    api.tabs.onUpdated.addListener((id, change) => {
      if (id === tab?.id && (change.url || change.status === "complete")) again();
    });
  }
  search.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && shown.length > 0) fill(tab.id, shown[0], tab.url);
    if (e.key === "Escape" && search.value) {
      e.preventDefault();
      search.value = "";
      clear.hidden = true;
      list();
    }
  });
  await list();
}

/** tpm2 copies [login]'s username or password itself (the password never comes to the browser). */
/**
 * While tpm2 waits for the user (the Trezor, or a question in tpm2's window): the list is hidden
 * and only [title] and [detail] show, big, until [work] is done.
 */
async function waitingFor(title, detail, work) {
  const box = document.getElementById("searchbox");
  const wasHidden = box.hidden;
  const wait = document.createElement("div");
  wait.className = "waiting";
  const big = document.createElement("b");
  big.textContent = title;
  wait.append(big, text(detail, "hint"));
  main.hidden = true;
  box.hidden = true;
  say("");
  main.before(wait);
  try {
    return await work();
  } finally {
    wait.remove();
    main.hidden = false;
    box.hidden = wasHidden;
  }
}

/** [work], shown as waiting for the Trezor when [login] is protected (tpm2 asks it then). */
function onTrezor(login, doing, work) {
  return login.protected === false ? work() : waitingFor("Confirm on your Trezor", `tpm2 asks it to ${doing} “${login.title}”.`, work);
}

async function copy(login, what) {
  say("");
  const copied = what === "password"
    ? await onTrezor(login, "open", () => ask({ action: "copy", id: login.id, what }))
    : await ask({ action: "copy", id: login.id, what });
  if (!copied.ok) return say(explain(copied), "error");
  say(what === "password" ? `Password of “${login.title}” copied (tpm2 clears it after a while).` : `Username “${login.username}” copied.`, "ok");
}

async function fill(tabId, login, url) {
  if (!url) return say(explain({ code: "not-a-page" }));
  const host = new URL(url).host;
  const request = { action: "fill", tabId, id: login.id, url, username: login.username, forPage: login.forPage !== false };
  say("");
  const filled = login.forPage === false
    ? await waitingFor("Answer in tpm2", `“${login.title}” is for ${login.url || "another site"}: tpm2 asks whether to add ${host} to its URLs, then the Trezor if it's protected.`, () => ask(request))
    : await onTrezor(login, "open", () => ask(request));
  if (!filled.ok) return say(explain(filled), "error");
  if (!filled.filled) return say("No login form found on the page.", "error");
  const done = filled.usernameOnly ? "Username filled in. On the password page, fill it again." : `“${login.title}” filled in.`;
  // The 2FA code, to copy for the next step (unless it went into the page already).
  if (filled.code && !filled.codeFilled) {
    const code = document.createElement("code");
    code.textContent = filled.code;
    return say(done, "ok", text("2FA code:", "hint"), code, button("Copy", () => navigator.clipboard.writeText(filled.code)));
  }
  say(done, "ok");
}

start().catch((e) => show(text(e.message, "error")));
