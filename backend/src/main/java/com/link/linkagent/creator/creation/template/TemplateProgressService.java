package com.link.linkagent.creator.creation.template;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单幕动画的实时进度：只保留「正在跑的那几幕」，不落库。
 *
 * <p>为什么单独做这件事：从提交到返回是一整段同步调用——模型思考可能几分钟，
 * 之后还有逐帧渲染、产物校验、视觉审片与上传，中途没有任何响应。
 * 界面只有一个「第 i/18 幕」的粗计数时，看到的就一直是 1/18，像卡死。
 * 这里把已经发生的阶段摊开，界面按真实阶段画进度，不按时间猜。
 *
 * <p>进程内判定：重启即清空。多实例部署时看不到别的实例在跑的那一幕，
 * 但每一幕最终以数据库里的模板状态为准，进度只影响显示，不影响结论。
 */
@Service
@ConditionalOnProperty(prefix = "creator.media", name = "enabled", havingValue = "true")
public class TemplateProgressService {

    /**
     * 阶段与权重：权重只用来把「这一幕」内的进度映射到整条进度条，是顺序刻度不是计时。
     * 界面文案直接用 {@link #label()}，两边不各写一套说法。
     */
    public enum Stage {
        PREPARE("读取契约", 0.04),
        THINK("模型写画面代码", 0.30),
        CHECK("静态检查", 0.36),
        RENDER("逐帧渲染", 0.66),
        VERIFY("校验产物", 0.80),
        VISION("视觉审片", 0.92),
        UPLOAD("上传登记", 0.97),
        FALLBACK("回退固定循环", 0.10);

        private final String label;
        private final double weight;

        Stage(String label, double weight) {
            this.label = label;
            this.weight = weight;
        }

        public String label() {
            return label;
        }

        public double weight() {
            return weight;
        }
    }

    /** 对外只暴露「正在跑什么」，不暴露线程与内部结构。 */
    public record Active(String sceneId, String stage, String stageLabel, double weight, String detail,
            int attempt, int round, int maxRounds, long elapsedMs, long stageElapsedMs) { }

    /** 超过这个时长还没收尾的记录当作残留（进程被杀或请求断开），不再展示。 */
    private static final long STALE_MS = 45 * 60 * 1000L;

    private static final class Entry {
        private final String task;
        private final String owner;
        private final String boardId;
        private final String sceneId;
        private final long startedAt;
        private volatile Stage stage = Stage.PREPARE;
        private volatile String detail = "";
        private volatile int attempt;
        private volatile int round;
        private volatile int maxRounds;
        private volatile long stageAt;

        private Entry(String task, String owner, String boardId, String sceneId) {
            this.task = task;
            this.owner = owner;
            this.boardId = boardId;
            this.sceneId = sceneId;
            this.startedAt = System.currentTimeMillis();
            this.stageAt = this.startedAt;
        }
    }

    private final Map<String, Entry> running = new ConcurrentHashMap<>();

    private static String key(String task, String owner, String boardId, String sceneId) {
        return task + "|" + owner + "|" + boardId + "|" + sceneId;
    }

    /** 进入生成入口时登记；同一幕重复登记按最后一次为准，不累加。 */
    public void start(String task, String owner, String boardId, String sceneId) {
        running.put(key(task, owner, boardId, sceneId),
                new Entry(task, owner, boardId, sceneId));
    }

    /**
     * 上报阶段。没有登记过就忽略：说明这一路没走生成入口（例如按冻结 HTML 重渲），
     * 这时凭空建一条记录只会在界面上留下一条永远不结束的假进度。
     */
    public void stage(String task, String owner, String boardId, String sceneId, Stage stage, String detail) {
        Entry entry = running.get(key(task, owner, boardId, sceneId));
        if (entry == null) return;
        if (stage != entry.stage) entry.stageAt = System.currentTimeMillis();
        entry.stage = stage;
        if (detail != null && !detail.isBlank()) entry.detail = detail;
    }

    /** 已产出第几版：界面用来说明「重试了几次」，比阶段更有解释力。 */
    public void attempt(String task, String owner, String boardId, String sceneId, int attempt) {
        Entry entry = running.get(key(task, owner, boardId, sceneId));
        if (entry == null) return;
        entry.attempt = attempt;
    }

    /** Agent 的轮次预算：只有走 Agent 的这一路才有意义，固定循环不调用。 */
    public void round(String task, String owner, String boardId, String sceneId, int round, int maxRounds) {
        Entry entry = running.get(key(task, owner, boardId, sceneId));
        if (entry == null) return;
        entry.round = round;
        entry.maxRounds = maxRounds;
    }

    public void finish(String task, String owner, String boardId, String sceneId) {
        running.remove(key(task, owner, boardId, sceneId));
    }

    /** 这一版故事板下所有正在生成的幕；界面按 sceneId 对到自己那一行。 */
    public List<Active> active(String task, String owner, String boardId) {
        long now = System.currentTimeMillis();
        List<Active> result = new ArrayList<>();
        for (Entry entry : running.values()) {
            if (!task.equals(entry.task) || !owner.equals(entry.owner) || !boardId.equals(entry.boardId)) continue;
            if (now - entry.startedAt > STALE_MS) {
                running.remove(key(entry.task, entry.owner, entry.boardId, entry.sceneId), entry);
                continue;
            }
            result.add(new Active(entry.sceneId, entry.stage.name(), entry.stage.label(), entry.stage.weight(),
                    entry.detail, entry.attempt, entry.round, entry.maxRounds, now - entry.startedAt,
                    now - entry.stageAt));
        }
        result.sort(Comparator.comparingLong(Active::elapsedMs).reversed());
        return result;
    }
}
