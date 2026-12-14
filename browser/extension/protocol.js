// The extension's side of tpm2's browser protocol (docs/browser-protocol.md): a new X25519 key pair
// each connection, the session key by HKDF-SHA256, then every message AES-256-GCM with the
// direction and a counter in the AAD. All of it is WebCrypto (Firefox 130, Chrome 133 and newer).

export const api = globalThis.browser ?? globalThis.chrome;

const INFO = "tpm2 browser channel v1";
const AAD = "tpm2-browser/1";
const encoder = new TextEncoder();
const decoder = new TextDecoder();

export const toBase64 = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes)));
export const fromBase64 = (text) => Uint8Array.from(atob(text), (c) => c.charCodeAt(0));

/** What tpm2 answered when it didn't do it: its code (e.g. "locked", "unknown") and why. */
export class Tpm2Error extends Error {
  constructor(code, message) {
    super(message || code);
    this.code = code;
  }
}

/**
 * One connection to tpm2, through the native host the browser starts (connectNative): hello, then
 * requests, each answered in turn.
 */
export class Connection {
  constructor(port) {
    this.port = port;
    this.pending = [];
    this.sent = 0;
    this.received = 0;
    port.onMessage.addListener((message) => this.pending.shift()?.resolve(message));
    port.onDisconnect.addListener(() => {
      const why = api.runtime.lastError?.message || "tpm2's native host ended";
      for (const p of this.pending) p.reject(new Tpm2Error("not-running", why));
      this.pending = [];
    });
  }

  exchange(message) {
    return new Promise((resolve, reject) => {
      this.pending.push({ resolve, reject });
      this.port.postMessage(message);
    });
  }

  /** The key agreement: ours and tpm2's public keys, the session key from them. */
  async hello() {
    const ours = await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]);
    const ourPublic = new Uint8Array(await crypto.subtle.exportKey("raw", ours.publicKey));
    const answer = await this.exchange({ type: "hello", key: toBase64(ourPublic) });
    if (answer.type !== "hello") throw new Tpm2Error(answer.code || "failed", answer.error);
    const theirPublic = fromBase64(answer.key);
    const theirs = await crypto.subtle.importKey("raw", theirPublic, { name: "X25519" }, false, []);
    const shared = await crypto.subtle.deriveBits({ name: "X25519", public: theirs }, ours.privateKey, 256);
    const base = await crypto.subtle.importKey("raw", shared, "HKDF", false, ["deriveKey"]);
    const salt = new Uint8Array(64);
    salt.set(ourPublic, 0);
    salt.set(theirPublic, 32);
    this.key = await crypto.subtle.deriveKey(
      { name: "HKDF", hash: "SHA-256", salt, info: encoder.encode(INFO) },
      base, { name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"],
    );
  }

  /** Asks tpm2 [action]; its answer, or a Tpm2Error with its code. */
  async request(action, fields = {}) {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const plain = encoder.encode(JSON.stringify({ action, ...fields }));
    const data = await crypto.subtle.encrypt(
      { name: "AES-GCM", iv, additionalData: encoder.encode(`${AAD} request ${this.sent++}`) }, this.key, plain,
    );
    const answer = await this.exchange({ type: "message", iv: toBase64(iv), data: toBase64(data) });
    if (answer.type !== "message") throw new Tpm2Error(answer.code || "failed", answer.error);
    const opened = await crypto.subtle.decrypt(
      { name: "AES-GCM", iv: fromBase64(answer.iv), additionalData: encoder.encode(`${AAD} response ${this.received++}`) },
      this.key, fromBase64(answer.data),
    );
    const result = JSON.parse(decoder.decode(opened));
    if (!result.ok) throw new Tpm2Error(result.code, result.error);
    return result;
  }

  close() {
    this.port.disconnect();
  }
}

/** A connection to tpm2, the key agreed; the caller closes it. */
export async function connect() {
  const connection = new Connection(api.runtime.connectNative("tpm2"));
  try {
    await connection.hello();
    return connection;
  } catch (e) {
    connection.close();
    throw e;
  }
}
