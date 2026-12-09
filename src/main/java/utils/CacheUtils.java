package utils;

import constants.Const;
import io.mangoo.cache.Cache;
import io.mangoo.cache.CacheProvider;
import io.mangoo.core.Application;
import org.apache.commons.lang3.StringUtils;

/**
 * Holds the WebAuthn challenges of pending registration and authentication flows.
 *
 * <p>A challenge is stored under a key of flow id, application and username. A flow id therefore
 * authorizes only the user it was created for, and concurrent flows of the same user do not
 * overwrite each other. A pointer from application and username to the latest flow id is kept for
 * clients that do not send the flow id back. Challenges are single use: they are removed as soon
 * as they are read. A lookup for a different username does not remove the stored challenge.</p>
 */
public final class CacheUtils {
    private static final String REGISTER = "-register-challenge";
    private static final String LOGIN = "-login-challenge";
    private static Cache cache;

    private CacheUtils() {}

    private static Cache cache() {
        if (cache == null) {
            cache = Application.getInstance(CacheProvider.class).getCache(Const.KARAKAL_CACHE_NAME);
        }

        return cache;
    }

    public static void cacheRegisterChallenge(String flowId, String appId, String username, byte[] challenge) {
        cache().put(challengeKey(flowId, appId, username, REGISTER), challenge);
        cache().put(pointerKey(appId, username, REGISTER), flowId);
    }

    public static byte[] getAndRemoveRegisterChallenge(String flowId, String appId, String username) {
        return getAndRemoveChallenge(flowId, appId, username, REGISTER);
    }

    public static void cacheLoginChallenge(String flowId, String appId, String username, byte[] challenge) {
        cache().put(challengeKey(flowId, appId, username, LOGIN), challenge);
        cache().put(pointerKey(appId, username, LOGIN), flowId);
    }

    public static byte[] getAndRemoveLoginChallenge(String flowId, String appId, String username) {
        return getAndRemoveChallenge(flowId, appId, username, LOGIN);
    }

    private static String pointerKey(String appId, String username, String suffix) {
        return appId + ":" + username + suffix;
    }

    private static String challengeKey(String flowId, String appId, String username, String suffix) {
        return "flow:" + flowId + ":" + appId + ":" + username + suffix;
    }

    private static byte[] getAndRemoveChallenge(String flowId, String appId, String username, String suffix) {
        String pointer = pointerKey(appId, username, suffix);
        String flow = flowId;

        if (StringUtils.isBlank(flow)) {
            // Fallback for clients that do not send the flow id back yet
            flow = cache().get(pointer);
            cache().remove(pointer);
        }

        if (StringUtils.isBlank(flow)) {
            return null;
        }

        String key = challengeKey(flow, appId, username, suffix);

        // Challenges are single use, a failed attempt must not leave a reusable challenge behind.
        // The mangoo cache offers no atomic get and remove, which is acceptable here as a
        // concurrent reader would need to present the very same valid assertion.
        // The key contains the username, so a lookup for someone else cannot remove this entry.
        byte[] challenge = cache().get(key);
        cache().remove(key);

        if (challenge != null && StringUtils.isNotBlank(flowId)) {
            String pointedFlow = cache().get(pointer);
            if (flow.equals(pointedFlow)) {
                cache().remove(pointer);
            }
        }

        return challenge;
    }
}
