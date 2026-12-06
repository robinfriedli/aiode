package net.robinfriedli.aiode.persist.interceptors;

import net.robinfriedli.aiode.entities.PlaylistItem;
import org.hibernate.Interceptor;
import org.hibernate.type.Type;
import org.slf4j.Logger;

import java.util.Date;

public class PlaylistItemTimestampInterceptor extends ChainableInterceptor {

    public PlaylistItemTimestampInterceptor(Interceptor next, Logger logger) {
        super(next, logger);
    }

    @Override
    public void onPersistChained(Object entity, Object id, Object[] state, String[] propertyNames, Type[] types) {
        if (entity instanceof PlaylistItem) {
            Date createdTimestamp = new Date();
            ((PlaylistItem) entity).setCreatedTimestamp(createdTimestamp);
            for (int i = 0; i < propertyNames.length; i++) {
                if ("createdTimestamp".equals(propertyNames[i])) {
                    state[i] = createdTimestamp;
                }
            }
        }
    }

}
