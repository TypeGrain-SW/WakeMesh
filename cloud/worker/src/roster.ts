import { ByteReader, toBase64Url } from "./bytes";
import { importPublicKey, signedContext, verifySignature } from "./crypto";
import { ApiError } from "./http";
import { MAX_MEMBERS } from "./limits";

/**
 * Who may use the group in the cloud. The owner signs it on the phone. It has no roles, rights, names, TLS or HPKE
 * keys: the relay does not need them.
 *
 * `route(16) group(16) epoch(8) owner(16) count(1) { device(16) length(2) signKey }* | length(2) signature`
 */
export interface Roster {
  route: string;
  group: string;
  epoch: number;
  owner: string;
  /** Device id to its public `sign` key, SPKI in base64url. */
  members: Map<string, string>;
}

export interface SignedRoster {
  roster: Roster;
  document: Uint8Array<ArrayBuffer>;
  signature: Uint8Array<ArrayBuffer>;
}

export async function readRoster(body: Uint8Array<ArrayBuffer>): Promise<SignedRoster> {
  const signed = parse(body);
  for (const key of signed.roster.members.values()) {
    if ((await importPublicKey(decodeKey(key))) === null) throw new ApiError(400, "BAD_ROSTER");
  }
  return signed;
}

export const isSignedBy = (signed: SignedRoster, signKey: string): Promise<boolean> =>
  verifySignature(decodeKey(signKey), signed.signature, signedContext("roster", signed.document));

export const decodeKey = (key: string): Uint8Array<ArrayBuffer> =>
  Uint8Array.from(atob(key.replaceAll("-", "+").replaceAll("_", "/")), (char) => char.charCodeAt(0));

function parse(body: Uint8Array<ArrayBuffer>): SignedRoster {
  try {
    const reader = new ByteReader(body);
    const route = reader.uuid();
    const group = reader.uuid();
    const epoch = reader.uint64();
    const owner = reader.uuid();
    const count = reader.uint8();
    const members = new Map<string, string>();
    for (let index = 0; index < count; index++) members.set(reader.uuid(), toBase64Url(reader.read(reader.uint16())));
    const document = body.slice(0, body.byteLength - reader.remaining);
    const signature = reader.read(reader.uint16());
    const isValid =
      reader.remaining === 0 && epoch > 0 && count <= MAX_MEMBERS && members.size === count && members.has(owner);
    if (!isValid) throw new ApiError(400, "BAD_ROSTER");
    return { roster: { route, group, epoch, owner, members }, document, signature };
  } catch (error) {
    if (error instanceof RangeError) throw new ApiError(400, "BAD_ROSTER");
    throw error;
  }
}
