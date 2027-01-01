const SECOND_MS = 1000;
const MINUTE_MS = 60 * SECOND_MS;
const HOUR_MS = 60 * MINUTE_MS;
const DAY_MS = 24 * HOUR_MS;

/** The same limit as `SecureFrame.MAX_BYTES` in the app. */
export const MAX_BODY_BYTES = 64 * 1024;
export const MAX_MEMBERS = 16;

/** The app never makes a message that lives longer, see ADR-004. */
export const MAX_TTL_SECONDS = DAY_MS / SECOND_MS;

/** Per sender and recipient, so one broken station cannot push out the messages of the phone. */
export const MAX_QUEUED_FRAMES = 128;
export const MAX_QUEUED_BYTES = 2 * 1024 * 1024;

/** Keys of accepted frames that are kept per sender and recipient. A forgotten one costs only a duplicate. */
export const MAX_REMEMBERED_KEYS = 1024;

/** Frames in one page of a replay, and frames sent over a socket that wait for a receipt. */
export const PAGE_FRAMES = 32;

export const CHALLENGE_MS = 2 * MINUTE_MS;
export const SESSION_MS = HOUR_MS;
export const MAX_SESSIONS_PER_DEVICE = 4;

export const RATE_WINDOW_MS = MINUTE_MS;
export const MAX_LOGINS_PER_WINDOW = 20;
export const MAX_REQUESTS_PER_WINDOW = 240;

/** A group nobody signed in to for this long is deleted with everything in it. */
export const IDLE_MS = 90 * DAY_MS;
