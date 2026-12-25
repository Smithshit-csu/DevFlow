/** 验证空指针修复同时保留空串、非空串和空白串的行为。 */
public final class NullSafeCheck {
    public static void main(String[] args) {
        if (!NullSafe.isEmpty(null) || !NullSafe.isEmpty("") || NullSafe.isEmpty("x") || NullSafe.isEmpty(" "))
            throw new AssertionError("isEmpty 行为不正确");
    }
}
