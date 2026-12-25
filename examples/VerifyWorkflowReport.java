import java.nio.file.Files;
import java.nio.file.Path;

/** 独立于 Agent 回答核对报告产物，断言失败通过非零进程退出码表达。 */
class VerifyWorkflowReport {
    public static void main(String[] args) throws Exception {
        String report = Files.readString(Path.of("workflow-demo/report.md"));
        if (!report.contains("review-ready")) throw new IllegalStateException("报告缺少 review-ready 标记");
        System.out.println("PASS: report contains review-ready");
    }
}
