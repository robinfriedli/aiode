package net.robinfriedli.aiode.persist.interceptors;

import com.google.common.collect.Lists;
import jakarta.persistence.FlushModeType;
import net.robinfriedli.aiode.boot.SpringPropertiesConfig;
import net.robinfriedli.aiode.entities.SanitizedEntity;
import net.robinfriedli.aiode.exceptions.InvalidCommandException;
import net.robinfriedli.aiode.exceptions.InvalidPropertyValueException;
import net.robinfriedli.aiode.persist.StaticSessionProvider;
import net.robinfriedli.aiode.persist.qb.QueryBuilderFactory;
import net.robinfriedli.aiode.util.Util;
import org.hibernate.Interceptor;
import org.hibernate.query.QueryFlushMode;
import org.hibernate.type.Type;

import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Interceptor that performs additional actions for entities implementing the {@link SanitizedEntity} interface, such as
 * normalizing whitespace in identifiers, checking identifier formatting rules and limiting maximum entity counts.
 */
public class SanitizingEntityInterceptor extends ChainableInterceptor {

    private final List<SanitizedEntity.CountUnit> countUnits = Lists.newArrayList();
    private final QueryBuilderFactory queryBuilderFactory;
    private final SpringPropertiesConfig springPropertiesConfig;

    public SanitizingEntityInterceptor(Interceptor next, QueryBuilderFactory queryBuilderFactory, SpringPropertiesConfig springPropertiesConfig) {
        super(next);
        this.queryBuilderFactory = queryBuilderFactory;
        this.springPropertiesConfig = springPropertiesConfig;
    }

    @Override
    public boolean onPersist(Object entity, Object id, Object[] state, String[] propertyNames, Type[] types) {
        if (entity instanceof SanitizedEntity sanitizedEntity) {
            Set<SanitizedEntity.IdentifierFormattingRule> identifierFormattingRules = sanitizedEntity.getIdentifierFormattingRules();

            for (SanitizedEntity.IdentifierFormattingRule identifierFormattingRule : identifierFormattingRules) {
                String identifier = sanitizedEntity.getIdentifier();
                if (!identifierFormattingRule.getPredicate().test(identifier)) {
                    String errorMessage = String.format(identifierFormattingRule.getErrorMessage(), identifier);
                    throw new InvalidPropertyValueException(errorMessage);
                }
            }
        }
        return super.onPersist(entity, id, state, propertyNames, types);
    }

    @Override
    public void onPersistChained(Object entity, Object id, Object[] state, String[] propertyNames, Type[] types) {
        if (entity instanceof SanitizedEntity sanitizedEntity) {
            sanitizedEntity.addCountUnit(countUnits, queryBuilderFactory, springPropertiesConfig);

            String identifier = sanitizedEntity.getIdentifier();
            String sanitizedIdentifier = Util.normalizeWhiteSpace(identifier);

            if (!identifier.equals(sanitizedIdentifier)) {
                sanitizedEntity.setSanitizedIdentifier(sanitizedIdentifier);
                for (int i = 0; i < state.length; i++) {
                    if (sanitizedEntity.getIdentifierPropertyName().equals(propertyNames[i])) {
                        state[i] = sanitizedIdentifier;
                    }
                }
            }
        }
    }

    @Override
    public void preFlush(Iterator<Object> entities) {
        StaticSessionProvider.consumeSession(session -> {
            for (SanitizedEntity.CountUnit countUnit : countUnits) {
                if (countUnit.getMaxEntityCount() > 0) {
                    Long count = countUnit.getCountQueryProducer().apply(session).build(session).setQueryFlushMode(QueryFlushMode.NO_FLUSH).uniqueResult();

                    if (count > countUnit.getMaxEntityCount()) {
                        throw new InvalidCommandException(countUnit.getErrorMessage());
                    }
                }
            }
        });

        super.preFlush(entities);
    }
}
