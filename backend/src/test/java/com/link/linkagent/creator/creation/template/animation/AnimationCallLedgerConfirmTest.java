package com.link.linkagent.creator.creation.template.animation;

import com.link.linkagent.creator.creation.billing.BillingExchangeRate;
import com.link.linkagent.creator.creation.mapper.CreationRuntimeMapper;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Call;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 未知费用的唯一出口。
 *
 * <p>这几条断言守的是一个闭环：会话里留下 UNKNOWN 就会阻断所有后续付费调用，
 * 如果确认动作不生效或金额记错，这个任务就永久停在「待核实」，只能改库。
 */
class AnimationCallLedgerConfirmTest {

    private final AnimationMapper mapper = mock(AnimationMapper.class);
    private final AnimationCallLedger ledger = new AnimationCallLedger(mapper,
            mock(CreationRuntimeMapper.class), mock(AnimationModelClient.class),
            new AnimationProperties(), mock(BillingExchangeRate.class),
            mock(PlatformTransactionManager.class));

    @Test
    void 按上限计入时逐条结算且汇总金额() {
        when(mapper.unknownCalls("s1")).thenReturn(List.of(
                call("c1", "0.300000"), call("c2", "0.200000")));
        when(mapper.confirmCharged("c1", new BigDecimal("0.300000"))).thenReturn(1);
        when(mapper.confirmCharged("c2", new BigDecimal("0.200000"))).thenReturn(1);

        var result = ledger.confirmUnknown("s1", true);

        assertEquals(2, result.count());
        assertEquals(new BigDecimal("0.500000"), result.amount());
        assertEquals("CONFIRMED_CHARGED", result.kind());
        verify(mapper, never()).confirmReleased("c1");
    }

    @Test
    void 确认未计费时释放预留且金额为零() {
        when(mapper.unknownCalls("s1")).thenReturn(List.of(call("c1", "0.300000")));
        when(mapper.confirmReleased("c1")).thenReturn(1);

        var result = ledger.confirmUnknown("s1", false);

        assertEquals(1, result.count());
        assertEquals(BigDecimal.ZERO, result.amount());
        assertEquals("CONFIRMED_RELEASED", result.kind());
        verify(mapper, never()).confirmCharged("c1", new BigDecimal("0.300000"));
    }

    @Test
    void 并发下已被别处结清的条目不计数() {
        when(mapper.unknownCalls("s1")).thenReturn(List.of(
                call("c1", "0.300000"), call("c2", "0.200000")));
        when(mapper.confirmCharged("c1", new BigDecimal("0.300000"))).thenReturn(0);
        when(mapper.confirmCharged("c2", new BigDecimal("0.200000"))).thenReturn(1);

        var result = ledger.confirmUnknown("s1", true);

        // 只统计真的改到的那一条：否则界面会显示「已确认 2 笔」但账上只多了一笔。
        assertEquals(1, result.count());
        assertEquals(new BigDecimal("0.200000"), result.amount());
    }

    /** 只关心调用标识与预留金额，其余字段与确认逻辑无关。 */
    private static Call call(String callId, String reserved) {
        return new Call(callId, "s1", "r1", "t1", "default", "b1", "scene1", "AUTHOR", 1, 0, "h", 0,
                "fp", "m", "low", 100, "{}", "UNKNOWN", null, null, null, null, null, null, null, null,
                null, null, new BigDecimal(reserved), null, "UNKNOWN");
    }
}
