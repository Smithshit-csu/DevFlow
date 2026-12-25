/** 验收 WorkerLimit 对负值、正常值和超过并发上限的请求。 */
public final class WorkerLimitCheck {
    public static void main(String[] args) {
        if (WorkerLimit.capacity(-5) != 0 || WorkerLimit.capacity(0) != 0
                || WorkerLimit.capacity(9) != 9 || WorkerLimit.capacity(12) != 12
                || WorkerLimit.capacity(50) != 12 || WorkerLimit.capacity(Integer.MAX_VALUE) != 12) {
            throw new AssertionError("WorkerLimit.capacity 的范围不符合要求");
        }
    }
}
