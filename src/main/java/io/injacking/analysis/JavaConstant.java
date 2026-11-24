package io.injacking.analysis;

import com.sun.source.tree.Tree;

/** Small, side-effect-free Java constant folder. Unsupported operations stay unknown. */
final class JavaConstant {
    static final Object UNKNOWN = new Object();
    private JavaConstant() {}

    static Object binary(Tree.Kind kind, Object left, Object right) {
        if (left == UNKNOWN || right == UNKNOWN) return UNKNOWN;
        try {
            if (kind == Tree.Kind.PLUS && (left instanceof String || right instanceof String)) {
                String a = String.valueOf(left), b = String.valueOf(right);
                return a.length() + (long) b.length() <= 65_536 ? a + b : UNKNOWN;
            }
            if ((left == null || right == null) && (kind == Tree.Kind.EQUAL_TO || kind == Tree.Kind.NOT_EQUAL_TO))
                return kind == Tree.Kind.EQUAL_TO ? left == right : left != right;
            if (left instanceof Boolean a && right instanceof Boolean b) return switch (kind) {
                case CONDITIONAL_AND, AND -> a && b;
                case CONDITIONAL_OR, OR -> a || b;
                case XOR -> a ^ b;
                case EQUAL_TO -> a == b;
                case NOT_EQUAL_TO -> a != b;
                default -> UNKNOWN;
            };
            if (!numeric(left) || !numeric(right)) return UNKNOWN;
            if (left instanceof Double || right instanceof Double) return floating(kind, number(left).doubleValue(), number(right).doubleValue(), false);
            if (left instanceof Float || right instanceof Float) return floating(kind, number(left).floatValue(), number(right).floatValue(), true);
            if (left instanceof Long || right instanceof Long) {
                // The shift result type depends only on the left operand.
                if (shift(kind) && !(left instanceof Long)) return integer(kind, number(left).intValue(), number(right).intValue());
                return wide(kind, number(left).longValue(), number(right).longValue());
            }
            return integer(kind, number(left).intValue(), number(right).intValue());
        } catch (ArithmeticException ex) { return UNKNOWN; }
    }

    static Object unary(Tree.Kind kind, Object value) {
        if (kind == Tree.Kind.LOGICAL_COMPLEMENT && value instanceof Boolean b) return !b;
        if (!numeric(value)) return UNKNOWN;
        Number n = number(value);
        return switch (kind) {
            case UNARY_PLUS -> value instanceof Character ? n.intValue() : value;
            case UNARY_MINUS -> value instanceof Double ? -n.doubleValue() : value instanceof Float ? (Object) (-n.floatValue())
                    : value instanceof Long ? (Object) (-n.longValue()) : -n.intValue();
            case BITWISE_COMPLEMENT -> value instanceof Long ? (Object) ~n.longValue() : ~n.intValue();
            default -> UNKNOWN;
        };
    }

    static Object cast(String type, Object value) {
        if (value == UNKNOWN) return UNKNOWN;
        if (type.equals("String") || type.equals("java.lang.String")) return value == null || value instanceof String ? value : UNKNOWN;
        if (type.equals("boolean")) return value instanceof Boolean ? value : UNKNOWN;
        if (!numeric(value)) return UNKNOWN;
        Number n = number(value);
        return switch (type) {
            case "byte" -> n.byteValue();
            case "short" -> n.shortValue();
            case "char" -> (char) n.intValue();
            case "int" -> n.intValue();
            case "long" -> n.longValue();
            case "float" -> n.floatValue();
            case "double" -> n.doubleValue();
            default -> UNKNOWN;
        };
    }

    static Object stringCall(String name, Object receiver, Object[] args) {
        if (!(receiver instanceof String text)) return UNKNOWN;
        for (Object arg : args) if (arg == UNKNOWN) return UNKNOWN;
        try {
            return switch (name) {
                case "length" -> args.length == 0 ? text.length() : UNKNOWN;
                case "isEmpty" -> args.length == 0 ? text.isEmpty() : UNKNOWN;
                case "charAt" -> args.length == 1 && integral(args[0]) ? text.charAt(number(args[0]).intValue()) : UNKNOWN;
                case "substring" -> args.length == 1 && integral(args[0]) ? text.substring(number(args[0]).intValue())
                        : args.length == 2 && integral(args[0]) && integral(args[1]) ? text.substring(number(args[0]).intValue(), number(args[1]).intValue()) : UNKNOWN;
                case "equals" -> args.length == 1 ? text.equals(args[0]) : UNKNOWN;
                case "equalsIgnoreCase" -> args.length == 1 && args[0] instanceof String s ? text.equalsIgnoreCase(s) : UNKNOWN;
                case "startsWith" -> args.length == 1 && args[0] instanceof String s ? text.startsWith(s) : UNKNOWN;
                case "endsWith" -> args.length == 1 && args[0] instanceof String s ? text.endsWith(s) : UNKNOWN;
                case "contains" -> args.length == 1 && args[0] instanceof String s ? text.contains(s) : UNKNOWN;
                case "trim" -> args.length == 0 ? text.trim() : UNKNOWN;
                case "strip" -> args.length == 0 ? text.strip() : UNKNOWN;
                default -> UNKNOWN;
            };
        } catch (IndexOutOfBoundsException ex) { return UNKNOWN; }
    }

    private static boolean numeric(Object value) { return value instanceof Number || value instanceof Character; }
    private static boolean integral(Object value) { return value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long || value instanceof Character; }
    private static Number number(Object value) { return value instanceof Character c ? Integer.valueOf(c) : (Number) value; }
    private static boolean shift(Tree.Kind kind) { return kind == Tree.Kind.LEFT_SHIFT || kind == Tree.Kind.RIGHT_SHIFT || kind == Tree.Kind.UNSIGNED_RIGHT_SHIFT; }

    private static Object integer(Tree.Kind kind, int a, int b) {
        return switch (kind) {
            case PLUS -> a + b;
            case MINUS -> a - b;
            case MULTIPLY -> a * b;
            case DIVIDE -> a / b;
            case REMAINDER -> a % b;
            case LEFT_SHIFT -> a << b;
            case RIGHT_SHIFT -> a >> b;
            case UNSIGNED_RIGHT_SHIFT -> a >>> b;
            case AND -> a & b;
            case OR -> a | b;
            case XOR -> a ^ b;
            case LESS_THAN -> a < b;
            case LESS_THAN_EQUAL -> a <= b;
            case GREATER_THAN -> a > b;
            case GREATER_THAN_EQUAL -> a >= b;
            case EQUAL_TO -> a == b;
            case NOT_EQUAL_TO -> a != b;
            default -> UNKNOWN;
        };
    }

    private static Object wide(Tree.Kind kind, long a, long b) {
        return switch (kind) {
            case PLUS -> a + b;
            case MINUS -> a - b;
            case MULTIPLY -> a * b;
            case DIVIDE -> a / b;
            case REMAINDER -> a % b;
            case LEFT_SHIFT -> a << b;
            case RIGHT_SHIFT -> a >> b;
            case UNSIGNED_RIGHT_SHIFT -> a >>> b;
            case AND -> a & b;
            case OR -> a | b;
            case XOR -> a ^ b;
            case LESS_THAN -> a < b;
            case LESS_THAN_EQUAL -> a <= b;
            case GREATER_THAN -> a > b;
            case GREATER_THAN_EQUAL -> a >= b;
            case EQUAL_TO -> a == b;
            case NOT_EQUAL_TO -> a != b;
            default -> UNKNOWN;
        };
    }

    private static Object floating(Tree.Kind kind, double a, double b, boolean single) {
        return switch (kind) {
            case PLUS -> single ? (Object) (float) (a + b) : a + b;
            case MINUS -> single ? (Object) (float) (a - b) : a - b;
            case MULTIPLY -> single ? (Object) (float) (a * b) : a * b;
            case DIVIDE -> single ? (Object) (float) (a / b) : a / b;
            case REMAINDER -> single ? (Object) (float) (a % b) : a % b;
            case LESS_THAN -> a < b;
            case LESS_THAN_EQUAL -> a <= b;
            case GREATER_THAN -> a > b;
            case GREATER_THAN_EQUAL -> a >= b;
            case EQUAL_TO -> a == b;
            case NOT_EQUAL_TO -> a != b;
            default -> UNKNOWN;
        };
    }
}
