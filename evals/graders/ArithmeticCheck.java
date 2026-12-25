/** 独立验收程序，保留在评测清单旁，模型工具不能访问工作区之外的测试源。 */
public final class ArithmeticCheck {
    public static void main(String[] args) {
        if (Calculator.add(2,3)!=5 || Calculator.add(-2,2)!=0 || Calculator.add(-5,-3)!=-8)
            throw new AssertionError("add 行为不正确");
    }
}
