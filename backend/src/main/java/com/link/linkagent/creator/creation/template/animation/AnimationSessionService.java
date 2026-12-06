package com.link.linkagent.creator.creation.template.animation;

import com.link.linkagent.creator.creation.template.animation.AnimationModels.Message;
import com.link.linkagent.creator.creation.template.animation.AnimationModels.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 整片逻辑会话：唯一的写入权、可回放的消息历史、可解释的上下文整理。
 *
 * <p>追加消息只在短事务里锁会话行，模型网络请求期间不持有任何数据库锁——
 * 一次模型调用可能几分钟，把行锁跨过去会让刷新页面都读不到状态。
 *
 * <p>历史永远追加，不做「每幕悄悄清空」；接近上下文上限时只追加一条确定性的 CONTEXT_CHECKPOINT，
 * 之后按「检查点 + 其后消息」构造请求，contextEpoch 递增。原始历史不删，缓存下降因此可解释。
 */
@Service
public class AnimationSessionService {
    private static final Logger log = LoggerFactory.getLogger(AnimationSessionService.class);

    private final AnimationMapper mapper;
    private final TransactionTemplate transactions;

    public AnimationSessionService(AnimationMapper mapper, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(manager);
    }

    public Optional<Session> find(String taskId, String ownerId) {
        return mapper.session(taskId, ownerId);
    }

    /** 按会话标识读取；运行恢复与状态视图用得到。 */
    public Optional<Session> byId(String sessionId) {
        return mapper.sessionById(sessionId);
    }

    public Session require(String sessionId) {
        return mapper.sessionById(sessionId).orElseThrow(() ->
                new IllegalStateException("动画会话不存在：" + sessionId));
    }

    /**
     * 取或建会话。唯一键 (task_id, owner_id) 保证一个视频只有一条会话；
     * 并发创建时后到者读到先到者，不产生第二条。
     */
    public Session ensure(String taskId, String ownerId, String protocolVersion, String bundleVersion,
            String inputSnapshot, String visualBible, String fingerprint) {
        var existing = mapper.session(taskId, ownerId);
        if (existing.isPresent()) return existing.get();
        Session fresh = new Session(UUID.randomUUID().toString(), taskId, ownerId, protocolVersion, bundleVersion,
                1, 1, inputSnapshot, visualBible, fingerprint, 0, 0, null, null, 0, null);
        try {
            mapper.insertSession(fresh);
        } catch (DuplicateKeyException race) {
            // 另一个请求刚建好：用它，不再插第二条。
        }
        return mapper.session(taskId, ownerId).orElseThrow(() ->
                new IllegalStateException("动画会话创建失败"));
    }

    /** 输入变化：递增代次并写入新快照，旧消息原样保留。 */
    public void bumpInput(String sessionId, long inputEpoch, String snapshot, String fingerprint) {
        mapper.bumpInput(sessionId, inputEpoch, snapshot, fingerprint);
    }

    /**
     * 追加一条消息。返回落库后的序号。
     *
     * <p>带 actionId 的工具结果按 (session, action, eventType) 幂等：重放同一动作时直接返回原序号，
     * 不重复追加，也不会因为「补写一条」让历史出现两个版本。
     */
    public long append(String sessionId, String runId, long inputEpoch, long contextEpoch, String sceneId,
            String role, String eventType, String content, String callId, String actionId) {
        String hash = sha256(content == null ? "" : content);
        if (actionId != null) {
            var existing = mapper.actionMessage(sessionId, actionId, eventType);
            if (existing.isPresent()) {
                if (!existing.get().contentHash().equals(hash))
                    throw new IllegalStateException("同一动作的结果内容不一致，已停止以免覆盖原结果");
                return existing.get().seq();
            }
        }
        try {
            Long seq = transactions.execute(status -> {
                Session locked = mapper.lockSession(sessionId);
                long next = locked.lastMessageSeq() + 1;
                Message message = new Message(next, sessionId, runId, inputEpoch, contextEpoch, sceneId, role,
                        eventType, content, callId, actionId, hash, null);
                mapper.insertMessage(message);
                mapper.advanceSeq(sessionId, next);
                return next;
            });
            return seq == null ? 0 : seq;
        } catch (DuplicateKeyException race) {
            return mapper.actionMessage(sessionId, actionId, eventType).map(Message::seq).orElse(0L);
        }
    }

    public List<Message> history(String sessionId) {
        return mapper.messages(sessionId, 0, 2000);
    }

    /** 从最近一条检查点开始的历史：检查点本身作为第一条上下文，之后的原始消息按序追加。 */
    public List<Message> sinceCheckpoint(String sessionId) {
        List<Message> all = history(sessionId);
        int last = -1;
        for (int index = 0; index < all.size(); index++) {
            if ("CONTEXT_CHECKPOINT".equals(all.get(index).eventType())) last = index;
        }
        if (last < 0) return all;
        List<Message> result = new ArrayList<>();
        result.add(all.get(last));
        result.addAll(all.subList(last + 1, all.size()));
        return result;
    }

    public long lastSeq(String sessionId) {
        return mapper.lastSeq(sessionId);
    }

    public long leaseGeneration(String sessionId) {
        Long value = mapper.leaseGeneration(sessionId);
        return value == null ? 0 : value;
    }

    /** 获取写入权；返回新代次。拿不到就是 SESSION_BUSY，由受理入口返回冲突。 */
    public long acquire(String sessionId, String runId, String owner, long seconds) {
        if (mapper.acquireLease(sessionId, runId, owner, seconds) != 1) return -1;
        return leaseGeneration(sessionId);
    }

    public boolean renew(String sessionId, String owner, long generation, long seconds) {
        return mapper.renewLease(sessionId, owner, generation, seconds) == 1;
    }

    public void release(String sessionId, String owner, long generation) {
        try {
            mapper.releaseLease(sessionId, owner, generation);
        } catch (RuntimeException error) {
            log.info("动画会话租约释放失败 会话={} 类型={}", sessionId, error.getClass().getSimpleName());
        }
    }

    /** 上下文整理：只递增代次并追加检查点消息；不调用额外模型做压缩。 */
    public void checkpoint(String sessionId, String runId, long inputEpoch, long contextEpoch, String content) {
        mapper.bumpContext(sessionId, null, null);
        append(sessionId, runId, inputEpoch, contextEpoch + 1, null, "system", "CONTEXT_CHECKPOINT", content, null, null);
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new IllegalStateException("运行环境不支持摘要", error);
        }
    }
}
