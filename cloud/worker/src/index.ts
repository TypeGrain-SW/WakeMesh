import { isUuid } from "./bytes";
import type { Env } from "./group";
import { ApiError } from "./http";

export { GroupRelay } from "./group";

/**
 * The route is a random id that the owner makes for the cloud and gives to the members over the protected channel. It
 * is not the id of the group and is never visible in the local network.
 */
export default {
  async fetch(request, env): Promise<Response> {
    const route = request.headers.get("WakeMesh-Route");
    if (!isUuid(route)) return new ApiError(400, "BAD_ROUTE").toResponse();
    const groups = env.JURISDICTION ? env.GROUPS.jurisdiction(env.JURISDICTION) : env.GROUPS;
    return groups.getByName(route).fetch(request);
  },
} satisfies ExportedHandler<Env>;
