import { ByteReader, concat, fromBase64Url, toBase64Url, uint64, uuidBytes } from "./bytes";
import { signedContext } from "./crypto";
import { CHALLENGE_MS } from "./limits";

/**
 * `nonce(16) expires(8) mac(32)`. The relay recognizes its own challenge and does not store it. A stranger who asks for
 * challenges therefore neither fills the storage nor disturbs the sign-in of a device.
 */
export async function createChallenge(key: ArrayBuffer, device: string, now: number): Promise<string> {
  const content = concat(crypto.getRandomValues(new Uint8Array(16)), uint64(now + CHALLENGE_MS));
  const mac = await crypto.subtle.sign("HMAC", await importKey(key), macInput(device, content));
  return toBase64Url(concat(content, new Uint8Array(mac)));
}

export interface Challenge {
  bytes: Uint8Array<ArrayBuffer>;
  /** The one spelling of it: base64url can write the same bytes in several ways. */
  id: string;
  expires: number;
}

/** Null when this relay did not make it for this device. It may have expired. */
export async function readChallenge(key: ArrayBuffer, device: string, text: unknown): Promise<Challenge | null> {
  const bytes = fromBase64Url(text);
  if (bytes?.byteLength !== 16 + 8 + 32) return null;
  const isOwn = await crypto.subtle.verify(
    "HMAC",
    await importKey(key),
    bytes.slice(24),
    macInput(device, bytes.slice(0, 24)),
  );
  return isOwn ? { bytes, id: toBase64Url(bytes), expires: new ByteReader(bytes.slice(16, 24)).uint64() } : null;
}

const macInput = (device: string, content: Uint8Array) => signedContext("challenge", uuidBytes(device), content);

const importKey = (key: ArrayBuffer) =>
  crypto.subtle.importKey("raw", key, { name: "HMAC", hash: "SHA-256" }, false, ["sign", "verify"]);
