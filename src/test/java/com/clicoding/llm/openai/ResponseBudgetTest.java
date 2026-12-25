package com.clicoding.llm.openai;

import com.clicoding.llm.LlmException;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

/** 超额流与损坏响应在解析边界失败，不把半截调用交给执行层。 */
class ResponseBudgetTest {
    @Test void nullOrArrayResponseIsReportedAsProtocolError() {
        assertThrows(LlmException.class,()->OpenAiCompatibleProvider.parse("null"));
        assertThrows(LlmException.class,()->OpenAiCompatibleProvider.parse("[]"));
    }
    @Test void oversizedSseLineIsRejected() {
        byte[] body=("data: "+"x".repeat(300_000)).getBytes(StandardCharsets.UTF_8);
        assertThrows(LlmException.class,()->OpenAiCompatibleProvider.parseSse(new ByteArrayInputStream(body),delta->{}));
    }
    @Test void toolIndexIsBounded() {
        String body="data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":100000,\"function\":{\"name\":\"bash\",\"arguments\":\"{}\"}}]}}]}\n\n";
        assertThrows(LlmException.class,()->OpenAiCompatibleProvider.parseSse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),delta->{}));
    }
}
