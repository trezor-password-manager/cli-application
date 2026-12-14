// The popup: the current tab's logins from tpm2; a click fills one in. What it says, it asks the
// background for (background.js), which talks to tpm2.

import { api } from "./protocol.js";

const main = document.getElementById("main");
const where = document.getElementById("where");
const searchBox = document.getElementById("searchbox");
const search = document.getElementById("search");
const count = document.getElementById("count");
const note = document.getElementById("note");

document.getElementById("close").addEventListener("click", () => window.close());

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

async function start() {
  const [tab] = await api.tabs.query({ active: true, currentWindow: true });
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
  where.textContent = status.vault ? `· ${status.vault}` : "";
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
    show(
      ...(query ? [] : [text(`Logins for ${host}:`, "hint")]),
      ...shown.map((login) => {
        const row = document.createElement("div");
        row.className = "row";
        const b = button("", () => fill(tab.id, login, found.url), "login");
        b.title = "Fill in";
        const title = document.createElement("b");
        title.textContent = login.title;
        const user = document.createElement("span");
        user.textContent = login.username || "no username";
        b.replaceChildren(title, user);
        // Another site's: shown, and filling asks tpm2 to add this one.
        if (login.forPage === false) {
          const site = document.createElement("span");
          site.className = "site";
          site.textContent = login.url || "no URL";
          b.append(site);
        }
        const user = button("User", () => copy(login, "username"), "copy");
        user.title = "Copy the username";
        user.disabled = !login.username;
        const pass = button("Pass", () => copy(login, "password"), "copy");
        pass.title = "Copy the password (tpm2 copies it; a protected one asks the Trezor)";
        row.append(b, user, pass);
        return row;
      }),
    );
  };
  let timer;
  search.addEventListener("input", () => {
    clearTimeout(timer);
    timer = setTimeout(list, 200);
  });
  search.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && shown.length > 0) fill(tab.id, shown[0], tab.url);
    if (e.key === "Escape" && search.value) {
      e.preventDefault();
      search.value = "";
      list();
    }
  });
  await list();
}

/** tpm2 copies [login]'s username or password itself (the password never comes to the browser). */
async function copy(login, what) {
  say(what === "password" ? `Copying the password of “${login.title}”… (a protected one asks the Trezor)` : "");
  const copied = await ask({ action: "copy", id: login.id, what });
  if (!copied.ok) return say(explain(copied), "error");
  say(what === "password" ? `Password of “${login.title}” copied (tpm2 clears it after a while).` : `Username “${login.username}” copied.`, "ok");
}

async function fill(tabId, login, url) {
  if (!url) return say(explain({ code: "not-a-page" }));
  const host = new URL(url).host;
  say(login.forPage === false
    ? `“${login.title}” is for ${login.url || "another site"}: tpm2 asks to add ${host} to its URLs…`
    : `Filling in “${login.title}”… (a protected one asks the Trezor)`);
  const filled = await ask({ action: "fill", tabId, id: login.id, url, username: login.username, forPage: login.forPage !== false });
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
