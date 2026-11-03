package com.link.linkagent.creator.creation.model;

import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 运行、预算与调用流水的最小契约，原始输入和执行租约不进入页面响应。 */
public final class CreationRuntimeModels {
    private CreationRuntimeModels() { }

    public record Workspace(String taskId, String ownerId, long workspaceRevision, String activeRunId,
                            BigDecimal budgetLimitCny, String budgetInitKey, String budgetInitHash, int subtitleSize,
                            String visualStyle, String visualStylePrompt, String visualAccent,
                            Integer visualRadius, BigDecimal visualGrid) {
        /** 测试与旧调用：没有覆盖值时按「跟随预设」处理。 */
        public Workspace(String taskId, String ownerId, long workspaceRevision, String activeRunId,
                         BigDecimal budgetLimitCny, String budgetInitKey, String budgetInitHash, int subtitleSize,
                         String visualStyle, String visualStylePrompt) {
            this(taskId, ownerId, workspaceRevision, activeRunId, budgetLimitCny, budgetInitKey, budgetInitHash,
                    subtitleSize, visualStyle, visualStylePrompt, null, null, null);
        }
    }
    public record Approval(String approvalId, String taskId, String ownerId, String approvalKind,
            String inputFingerprint, BigDecimal maxAdditionalCostCny, String idempotencyKey,
            String requestHash, String status, LocalDateTime approvedAt) { }
    public record Run(String runId, String taskId, String ownerId, String kind, String status, String stage,
            String parentRunId, String approvalId, BigDecimal authorizationLimitCny, String inputFingerprint,
            String requestJson, String idempotencyKey, String requestHash, long runRevision,
            String leaseOwner, long leaseGeneration, LocalDateTime leaseExpiresAt, String dependencyId,
            int attemptCount, String resultJson, String errorCode, LocalDateTime startedAt,
            LocalDateTime completedAt, LocalDateTime createTime) { }
    public record Charge(String entryId, String chargeKey, String taskId, String ownerId, String runId,
            String approvalId, long leaseGeneration, String capability, BigDecimal reservedCny,
            BigDecimal knownCostCny, String status, String settlementKind, String evidenceRef,
            String priceSnapshotJson, LocalDateTime sentAt) { }
    public record Totals(BigDecimal knownCny, BigDecimal reservedCny, BigDecimal unknownCny, int overrunCount) {
        public BigDecimal occupied() { return knownCny.add(reservedCny).add(unknownCny); }
    }
    public record Budget(BigDecimal limitCny, BigDecimal knownCny, BigDecimal reservedCny,
            BigDecimal unknownCny, BigDecimal remainingCny, boolean paidCallsBlocked) { }
    public record RunView(String runId, String kind, String status, String stage, String parentRunId,
            long runRevision, int attemptCount, String errorCode, LocalDateTime startedAt, LocalDateTime completedAt) {
        public static RunView from(Run run) {
            return new RunView(run.runId(), run.kind(), run.status(), run.stage(), run.parentRunId(),
                    run.runRevision(), run.attemptCount(), run.errorCode(), run.startedAt(), run.completedAt());
        }
    }
    public record Snapshot(boolean initialized, long workspaceRevision, Budget budget,
            RunView activeRun, boolean executionAvailable, String budgetScope, Integer subtitleSize,
            String visualStyle, String visualStylePrompt, String visualAccent, Integer visualRadius,
            BigDecimal visualGrid) { }
    public record InitializeBudgetRequest(
            @NotNull @Min(-1) Long expectedWorkspaceRevision,
            @NotNull @DecimalMin("0.000001") @Digits(integer = 12, fraction = 6) BigDecimal budgetLimitCny) { }
    public record UpdateStyleRequest(
            @NotNull @Min(0) Long expectedWorkspaceRevision,
            @NotBlank @Pattern(regexp = "[a-z0-9-]{2,32}") String styleId,
            @Size(max = 500) String stylePrompt,
            @Pattern(regexp = "^#[0-9a-fA-F]{6}$|^$", message = "强调色须为 #rrggbb") String accent,
            @Min(0) @Max(24) Integer radius,
            @DecimalMin("0") @DecimalMax("1") BigDecimal grid) { }
    public record UpdateSubtitleRequest(
            @NotNull @Min(0) Long expectedWorkspaceRevision,
            @NotNull @Min(24) @Max(60) Integer subtitleSize) { }
    public record UpdateBudgetRequest(
            @NotNull @Min(0) Long expectedWorkspaceRevision,
            @NotNull @DecimalMin("0.000001") @Digits(integer = 12, fraction = 6) BigDecimal budgetLimitCny) { }
}
