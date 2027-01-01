import { ByteReader } from "./bytes";
import { ApiError } from "./http";

/** The open part of a protected WM/1 frame, see ADR-004. The rest is encrypted for the recipient. */
export interface FrameHeader {
  group: string;
  sender: string;
  recipient: string;
}

/** Header, signature with its length, `enc` and the tag: no frame is shorter. */
const MIN_BYTES = 58 + 2 + 1 + 48 + 1;

export function readFrameHeader(frame: Uint8Array<ArrayBuffer>): FrameHeader {
  if (frame.byteLength < MIN_BYTES) throw new ApiError(400, "BAD_FRAME");
  const reader = new ByteReader(frame);
  if (reader.uint8() !== 1 || reader.uint8() !== 1) throw new ApiError(400, "UNSUPPORTED_VERSION");
  return { group: reader.uuid(), sender: reader.uuid(), recipient: reader.uuid() };
}
