import { concat } from "./bytes";

const ECDSA = { name: "ECDSA", namedCurve: "P-256" } as const;
const COORDINATE_BYTES = 32;
const encoder = new TextEncoder();

/** Bytes to sign for one purpose. A signature made for another purpose or server never fits. */
export const signedContext = (purpose: string, ...parts: Uint8Array[]): Uint8Array<ArrayBuffer> =>
  concat(encoder.encode(`WakeMesh/cloud/${purpose}/1`), new Uint8Array(1), ...parts);

export const sha256 = async (bytes: Uint8Array<ArrayBuffer>): Promise<Uint8Array<ArrayBuffer>> =>
  new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));

export async function sameSecret(actual: string, expected: string): Promise<boolean> {
  const [a, b] = await Promise.all([sha256(encoder.encode(actual)), sha256(encoder.encode(expected))]);
  return crypto.subtle.timingSafeEqual(a, b);
}

/** False for a wrong signature, a wrong key and bytes that are neither. */
export async function verifySignature(
  spki: Uint8Array<ArrayBuffer>,
  signature: Uint8Array<ArrayBuffer>,
  signed: Uint8Array<ArrayBuffer>,
): Promise<boolean> {
  const raw = rawSignature(signature);
  const key = await importPublicKey(spki);
  if (raw === null || key === null) return false;
  return crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, key, raw, signed);
}

export async function importPublicKey(spki: Uint8Array<ArrayBuffer>): Promise<CryptoKey | null> {
  try {
    return await crypto.subtle.importKey("spki", spki, ECDSA, false, ["verify"]);
  } catch {
    return null;
  }
}

/** Java signs in DER, WebCrypto reads two numbers of a fixed length. */
function rawSignature(der: Uint8Array<ArrayBuffer>): Uint8Array<ArrayBuffer> | null {
  if (der[0] !== 0x30 || der[1] !== der.byteLength - 2) return null;
  const first = derInteger(der, 2);
  if (first === null) return null;
  const second = derInteger(der, first.end);
  if (second === null || second.end !== der.byteLength) return null;
  return concat(first.value, second.value);
}

function derInteger(der: Uint8Array<ArrayBuffer>, start: number): { value: Uint8Array; end: number } | null {
  const size = der[start + 1];
  if (der[start] !== 0x02 || size === undefined || size === 0) return null;
  const end = start + 2 + size;
  if (end > der.byteLength) return null;
  const digits = der.slice(start + 2, end);
  const significant = digits[0] === 0 ? digits.slice(1) : digits;
  if (significant.byteLength > COORDINATE_BYTES) return null;
  const value = new Uint8Array(COORDINATE_BYTES);
  value.set(significant, COORDINATE_BYTES - significant.byteLength);
  return { value, end };
}
