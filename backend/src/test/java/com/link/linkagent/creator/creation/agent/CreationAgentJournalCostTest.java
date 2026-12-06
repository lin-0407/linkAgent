package com.link.linkagent.creator.creation.agent;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class CreationAgentJournalCostTest {

    @Test
    void convertsTokensWithConfiguredPricesAndRate() {
        BigDecimal cost = CreationAgentJournal.cost(1000, 500,
                new BigDecimal("0.20"), new BigDecimal("0.80"), new BigDecimal("7.20"));
        // (1000*0.20 + 500*0.80) USD / 1e6 * 7.20
        assertThat(cost).isEqualByComparingTo("0.004320");
    }

    @Test
    void unknownUsageIsZeroRatherThanGuessed() {
        assertThat(CreationAgentJournal.cost(null, 500, new BigDecimal("0.2"), new BigDecimal("0.8"),
                new BigDecimal("7.2"))).isEqualByComparingTo("0");
        assertThat(CreationAgentJournal.cost(100, null, new BigDecimal("0.2"), new BigDecimal("0.8"),
                new BigDecimal("7.2"))).isEqualByComparingTo("0");
    }

    @Test
    void negativeCountsDoNotCreateNegativeCost() {
        assertThat(CreationAgentJournal.cost(-10, -10, new BigDecimal("0.2"), new BigDecimal("0.8"),
                new BigDecimal("7.2"))).isEqualByComparingTo("0");
    }
}
