package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 事实闸门的判定口径：宁可漏掉弱数字，也不能误伤正常文案。 */
class FactGuardTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static FactGuard.Report check(String brief, String materials, String narration,
            String title, List<String> body) throws Exception {
        var document = JSON.readTree("{\"topic\":\"" + brief + "\",\"coreMessage\":\"\",\"audience\":\"\",\"constraints\":\"\"}");
        var source = JSON.readTree("{\"materials\":[{\"content\":\"" + materials + "\"}]}");
        return FactGuard.check(document, source,
                List.of(new FactGuard.SceneText("s1", title, body, narration)));
    }

    @Test
    void 无出处的百分比必须拦下() throws Exception {
        var report = check("接口幂等", "重复请求会造成重复下单", "服务端先检查这个编号",
                "如何识别重复请求", List.of("83% 的重复请求由此产生"));
        assertEquals(1, report.violations().size());
        assertTrue(report.violations().get(0).contains("83%"));
        assertTrue(report.violations().get(0).startsWith("第1幕正文"));
    }

    @Test
    void 材料里出现过的数字放行() throws Exception {
        var report = check("接口幂等", "约 83% 的重复请求可以拦掉", "服务端先检查这个编号",
                "如何识别重复请求", List.of("83% 的重复请求可以拦掉"));
        assertTrue(report.passed(), () -> report.violations().toString());
    }

    @Test
    void 序号与标识符不参与判定() throws Exception {
        var report = check("接口幂等", "说明", "旁白",
                "如何识别重复请求", List.of("01 客户端携带编号", "编码 H.264，分辨率 1280x720", "3 个步骤"));
        assertTrue(report.passed(), () -> report.violations().toString());
    }

    @Test
    void 带单位的中文数字折成阿拉伯数字后比对() throws Exception {
        var document = JSON.readTree("{\"topic\":\"\",\"coreMessage\":\"\",\"audience\":\"\",\"constraints\":\"\"}");
        var source = JSON.readTree("{\"materials\":[]}");
        var report = FactGuard.check(document, source,
                List.of(new FactGuard.SceneText("s1", "标题", List.of("八十三% 的请求可以拦掉"), "旁白")));
        assertEquals(1, report.violations().size());
        // 报错文案给原文，用户才知道屏幕上到底写了什么；比对用的是归一后的 83%。
        assertTrue(report.violations().get(0).contains("八十三%"));
    }

    @Test
    void 旁白里的数字同样要校验() throws Exception {
        var report = check("接口幂等", "重复请求会造成重复下单", "83% 的重复请求由此产生",
                "如何识别重复请求", List.of("客户端携带请求编号"));
        assertEquals(1, report.violations().size());
        assertTrue(report.violations().get(0).startsWith("第1幕旁白"), report.violations()::toString);
    }

    @Test
    void 目标时长里的秒数不算编造() throws Exception {
        var document = JSON.readTree("{\"topic\":\"\",\"targetDurationMs\":60000}");
        var source = JSON.readTree("{\"materials\":[]}");
        var report = FactGuard.check(document, source,
                List.of(new FactGuard.SceneText("s1", "标题", List.of(), "60 秒讲完幂等")));
        assertTrue(report.passed(), report.violations()::toString);
    }

    @Test
    void 全角数字归一后同一事实() {
        var tokens = FactGuard.extract("占比 ８３％", "测试");
        assertEquals(List.of("83%"), tokens.stream().map(FactGuard.Token::normalized).toList());
    }

    @Test
    void 带单位的个位数仍然判定() {
        var tokens = FactGuard.extract("8 秒内给出结果", "测试");
        assertEquals(List.of("8秒"), tokens.stream().map(FactGuard.Token::normalized).toList());
    }

    @Test
    void 模糊量不参与判定() {
        var tokens = FactGuard.extract("十几秒就能完成", "测试");
        assertTrue(tokens.isEmpty(), tokens::toString);
    }
}
