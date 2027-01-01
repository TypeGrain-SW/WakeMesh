import { MAX_BODY_BYTES } from "./limits";

/** An answer with a stable code. It never contains a part of the request. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    readonly details: Record<string, number> = {},
    readonly headers: Record<string, string> = {},
  ) {
    super(code);
  }

  toResponse(): Response {
    return Response.json({ error: this.code, ...this.details }, { status: this.status, headers: this.headers });
  }
}

/** Stops reading at the limit: Content-Length can be absent or wrong. */
export async function readBody(request: Request): Promise<Uint8Array<ArrayBuffer>> {
  if (request.body === null) return new Uint8Array();
  const chunks: Uint8Array[] = [];
  let size = 0;
  const reader: ReadableStreamDefaultReader<Uint8Array> = request.body.getReader();
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > MAX_BODY_BYTES) {
      await reader.cancel();
      throw new ApiError(413, "TOO_LARGE");
    }
    chunks.push(value);
  }
  const body = new Uint8Array(size);
  let offset = 0;
  for (const chunk of chunks) {
    body.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return body;
}

/** A decimal number without a sign. Anything else is an error, not zero. */
export function parseNumber(text: string | null, max = Number.MAX_SAFE_INTEGER): number {
  if (text === null || !/^\d{1,16}$/.test(text)) throw new ApiError(400, "BAD_NUMBER");
  const value = Number(text);
  if (value > max) throw new ApiError(400, "BAD_NUMBER");
  return value;
}
