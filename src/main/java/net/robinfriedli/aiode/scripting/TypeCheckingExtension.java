package net.robinfriedli.aiode.scripting;

import com.google.common.collect.Lists;
import net.robinfriedli.aiode.Aiode;
import org.codehaus.groovy.ast.ClassCodeVisitorSupport;
import org.codehaus.groovy.ast.ClassHelper;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.expr.*;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.syntax.Types;
import org.codehaus.groovy.transform.sc.StaticCompilationMetadataKeys;
import org.codehaus.groovy.transform.stc.AbstractTypeCheckingExtension;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingSupport;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;

import javax.annotation.Nullable;
import java.util.List;

// invoked by groovy
@SuppressWarnings("unused")
public class TypeCheckingExtension extends AbstractTypeCheckingExtension {

    private GroovyVariableManager groovyVariableManager;
    private GroovyWhitelistManager groovyWhitelistManager;

    public TypeCheckingExtension(StaticTypeCheckingVisitor typeCheckingVisitor) {
        super(typeCheckingVisitor);
    }

    @Override
    public void onMethodSelection(Expression expression, MethodNode target) {
        initGroovyWhitelistManager();
        ClassNode declaringClass = target.getDeclaringClass();
        boolean isGenerated = !(expression.getColumnNumber() > 0 && expression.getLineNumber() > 0);
        // declaring class is the Script itself or a class declared within the script, always allow those methods
        if (!declaringClass.isScript() && !declaringClass.isPrimaryClassNode()) {
            Class<?> type = declaringClass.getTypeClass();
            String methodName = target.getName();

            if (!groovyWhitelistManager.checkMethodCall(type, methodName, isGenerated)) {
                if (isGenerated) {
                    // groovy ignores static type errors for certain generated method calls, even if 'groovy.stc.debug'
                    // is enabled, throw exception immediately
                    throw new SecurityException(String.format("Forbidden usage of generated method: %s#%s", type.getSimpleName(), methodName));
                } else {
                    addStaticTypeError(String.format("Method invocation not allowed %s#%s", type.getSimpleName(), methodName), expression);
                }
            }
        }
        super.onMethodSelection(expression, target);
    }

    @Override
    public boolean handleUnresolvedVariableExpression(VariableExpression vexp) {
        initGroovyVariableManager();
        Object variable = groovyVariableManager.getVariable(vexp.getName());
        if (variable != null) {
            storeType(vexp, ClassHelper.make(variable.getClass()));
            setHandled(true);
            return true;
        }
        return super.handleUnresolvedVariableExpression(vexp);
    }

    @Override
    public boolean beforeVisitMethod(MethodNode node) {
        forbidFinalizeOverride(node);
        return super.beforeVisitMethod(node);
    }

    @Override
    public void afterVisitMethod(MethodNode node) {
        ExpressionChecker expressionChecker = new ExpressionChecker(context.getSource());
        expressionChecker.visitMethod(node);
        super.afterVisitMethod(node);
    }

    @Override
    public boolean beforeVisitClass(ClassNode node) {
        for (MethodNode method : node.getMethods()) {
            forbidFinalizeOverride(method);
        }
        return super.beforeVisitClass(node);
    }

    @Override
    public void afterVisitClass(ClassNode node) {
        ExpressionChecker expressionChecker = new ExpressionChecker(context.getSource());
        expressionChecker.visitClass(node);
        super.afterVisitClass(node);
    }

    private void initGroovyVariableManager() {
        if (groovyVariableManager == null) {
            groovyVariableManager = Aiode.get().getGroovyVariableManager();
        }
    }

    private void initGroovyWhitelistManager() {
        if (groovyWhitelistManager == null) {
            groovyWhitelistManager = Aiode.get().getGroovySandboxComponent().getGroovyWhitelistManager();
        }
    }

    private void forbidFinalizeOverride(MethodNode methodNode) {
        if (methodNode.getName().equals("finalize") && methodNode.getParameters().length == 0) {
            addStaticTypeError("Overriding finalize() method is not allowed", methodNode);
        }
    }

    private class ExpressionChecker extends ClassCodeVisitorSupport {

        private final SourceUnit sourceUnit;

        private ExpressionChecker(SourceUnit sourceUnit) {
            this.sourceUnit = sourceUnit;
        }

        @Override
        protected SourceUnit getSourceUnit() {
            return sourceUnit;
        }

        @Override
        public void visitBinaryExpression(BinaryExpression expression) {
            Expression leftExpression = expression.getLeftExpression();
            int operation = expression.getOperation().getType();

            if (operation == Types.LEFT_SQUARE_BRACKET) {
                checkSubscriptAccess(expression);
            }

            if (Types.isAssignment(operation)
                && leftExpression instanceof BinaryExpression subscript
                && subscript.getOperation().getType() == Types.LEFT_SQUARE_BRACKET) {

                checkSubscriptWriteAccess(subscript);
            }

            if (leftExpression instanceof PropertyExpression propertyExpression && Types.ofType(expression.getOperation().getType(), Types.ASSIGNMENT_OPERATOR)) {
                Expression objectExpression = propertyExpression.getObjectExpression();
                Object propertyOwner = objectExpression.getNodeMetaData(StaticCompilationMetadataKeys.PROPERTY_OWNER);

                if (propertyOwner instanceof ClassNode ownerType) {
                    if (!ownerType.isScript() && !ownerType.isPrimaryClassNode()) {
                        Class<?> typeClass = ownerType.getTypeClass();
                        String property = propertyExpression.getPropertyAsString();

                        if (!groovyWhitelistManager.checkPropertyWriteAccess(typeClass, property)) {
                            addStaticTypeError(String.format("Property write access is not allowed: %s.%s", typeClass.getSimpleName(), property), expression);
                        }
                    }
                } else {
                    addStaticTypeError("Could not identify owner of property", expression);
                }
            }
            super.visitBinaryExpression(expression);
        }

        @Override
        public void visitMethodPointerExpression(MethodPointerExpression expression) {
            Expression expr = expression.getExpression();

            ClassNode classNode = getClassNodeForExpression(expr);

            if (classNode != null && !classNode.isScript() && !classNode.isPrimaryClassNode()) {
                Class<?> typeClass = classNode.getTypeClass();

                String methodName = getMethodPointerConstantMethodName(expression);
                if (methodName != null) {
                    boolean isGenerated = !(expression.getColumnNumber() > 0 && expression.getLineNumber() > 0);

                    if (!groovyWhitelistManager.checkMethodCall(typeClass, methodName, isGenerated)) {
                        addStaticTypeError(String.format("Method pointer not allowed %s#%s", typeClass.getSimpleName(), methodName), expression);
                    }
                }
            } else if (classNode == null) {
                addStaticTypeError("Could not determine target class for MethodPointerExpression", expression);
            }

            super.visitMethodPointerExpression(expression);
        }

        @Override
        public void visitPrefixExpression(PrefixExpression expression) {
            checkSubscriptMutation(expression.getExpression());
            super.visitPrefixExpression(expression);
        }

        @Override
        public void visitPostfixExpression(PostfixExpression expression) {
            checkSubscriptMutation(expression.getExpression());
            super.visitPostfixExpression(expression);
        }

        private void checkSubscriptAccess(BinaryExpression expression) {
            initGroovyWhitelistManager();

            ClassNode receiverType = getType(expression.getLeftExpression());
            ClassNode indexType = getType(expression.getRightExpression());

            // Numeric array indexing is compiled directly to array access
            if (receiverType.isArray()
                && ClassHelper.getWrapper(indexType).isDerivedFrom(ClassHelper.Number_TYPE)) {
                return;
            }

            receiverType = ClassHelper.getWrapper(receiverType);

            // Prevent map subscripts with string keys from resolving to
            // DefaultGroovyMethods.getAt(Object, String), which performs
            // dynamic property access instead of a map lookup.
            if (receiverType.implementsInterface(ClassHelper.MAP_TYPE)
                || receiverType.equals(ClassHelper.MAP_TYPE)) {

                if (indexType.equals(ClassHelper.STRING_TYPE)
                    || indexType.isDerivedFrom(ClassHelper.GSTRING_TYPE)) {

                    Expression indexExpression = expression.getRightExpression();

                    CastExpression castExpression = new CastExpression(
                        ClassHelper.OBJECT_TYPE,
                        indexExpression
                    );

                    castExpression.setSourcePosition(indexExpression);
                    storeType(castExpression, ClassHelper.OBJECT_TYPE);

                    expression.setRightExpression(castExpression);
                    indexType = ClassHelper.OBJECT_TYPE;
                }
            }

            ClassNode[] argumentTypes = {indexType};

            List<MethodNode> extensionMethods =
                StaticTypeCheckingSupport.findDGMMethodsByNameAndArguments(
                    sourceUnit.getClassLoader(),
                    receiverType,
                    "getAt",
                    argumentTypes
                );

            List<MethodNode> instanceMethods =
                StaticTypeCheckingSupport.chooseBestMethod(
                    receiverType,
                    receiverType.getMethods("getAt"),
                    argumentTypes
                );

            if (extensionMethods.isEmpty() && instanceMethods.isEmpty()) {
                throw new SecurityException(
                    "Could not resolve subscript access on " + receiverType.getName()
                );
            }

            extensionMethods.forEach(this::checkSubscriptMethod);
            instanceMethods.forEach(this::checkSubscriptMethod);
        }

        private void checkSubscriptMethod(MethodNode method) {
            ClassNode declaringClass = method.getDeclaringClass();

            if (!declaringClass.isScript() && !declaringClass.isPrimaryClassNode()) {
                Class<?> type = declaringClass.getTypeClass();

                if (!groovyWhitelistManager.checkMethodCall(type, method.getName(), false)) {
                    throw new SecurityException(String.format(
                        "Forbidden subscript access: %s#%s",
                        type.getSimpleName(),
                        method.getName()
                    ));
                }
            }
        }

        private void checkSubscriptWriteAccess(BinaryExpression expression) {
            initGroovyWhitelistManager();

            ClassNode receiverType = ClassHelper.getWrapper(
                getType(expression.getLeftExpression())
            );

            ClassNode indexType = ClassHelper.getWrapper(
                getType(expression.getRightExpression())
            );

            // Native array writes do not require a putAt invocation.
            if (receiverType.isArray() && !expression.isSafe()
                && indexType.isDerivedFrom(ClassHelper.Number_TYPE)) {
                return;
            }

            // Apply the same map key normalization as for subscript reads.
            if (receiverType.equals(ClassHelper.MAP_TYPE)
                || receiverType.implementsInterface(ClassHelper.MAP_TYPE)) {

                if (indexType.equals(ClassHelper.STRING_TYPE)
                    || indexType.isDerivedFrom(ClassHelper.GSTRING_TYPE)) {

                    Expression indexExpression = expression.getRightExpression();

                    CastExpression castExpression = new CastExpression(
                        ClassHelper.OBJECT_TYPE,
                        indexExpression
                    );

                    castExpression.setSourcePosition(indexExpression);
                    storeType(castExpression, ClassHelper.OBJECT_TYPE);

                    expression.setRightExpression(castExpression);
                    indexType = ClassHelper.OBJECT_TYPE;
                }
            }

            List<MethodNode> methods = Lists.newArrayList(
                receiverType.getMethods("putAt")
            );

            methods.addAll(
                StaticTypeCheckingSupport.findDGMMethodsForClassNode(
                    sourceUnit.getClassLoader(),
                    receiverType,
                    "putAt"
                )
            );

            ClassNode finalIndexType = indexType;

            List<MethodNode> candidates = methods.stream()
                .filter(method -> method.getParameters().length == 2)
                .filter(method -> StaticTypeCheckingSupport.isAssignableTo(
                    finalIndexType,
                    ClassHelper.getWrapper(
                        method.getParameters()[0].getType()
                    )
                ))
                .toList();

            if (candidates.isEmpty()) {
                throw new SecurityException(
                    "Could not resolve subscript write access on "
                        + receiverType.getName()
                );
            }

            candidates.forEach(this::checkSubscriptMethod);
        }

        private void checkSubscriptMutation(Expression expression) {
            if (expression instanceof BinaryExpression subscript
                && subscript.getOperation().getType() == Types.LEFT_SQUARE_BRACKET) {

                checkSubscriptWriteAccess(subscript);
            }
        }
    }

    @Nullable
    static ClassNode getClassNodeForExpression(Expression expr) {
        if (expr instanceof ClassExpression classExpression) {
            return classExpression.getType();
        } else if (expr instanceof VariableExpression variableExpression) {
            Object inferredReturnType = variableExpression.getMetaDataMap().get(StaticTypesMarker.INFERRED_RETURN_TYPE);
            if (inferredReturnType instanceof ClassNode) {
                return (ClassNode) inferredReturnType;
            }
        } else if (expr instanceof PropertyExpression propertyExpression) {
            Object inferredType = propertyExpression.getMetaDataMap().get(StaticTypesMarker.INFERRED_TYPE);

            if (inferredType instanceof ClassNode) {
                return (ClassNode) inferredType;
            }
        }

        return null;
    }

    @Nullable
    static String getMethodPointerConstantMethodName(MethodPointerExpression expression) {
        Expression methodNameExpression = expression.getMethodName();

        if (methodNameExpression instanceof ConstantExpression) {
            Object value = ((ConstantExpression) methodNameExpression).getValue();
            if (value instanceof String) {
                return (String) value;
            }
        }

        return null;
    }

}
