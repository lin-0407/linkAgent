package com.link.linkagent.creator.creation.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.link.linkagent.creator.creation.asset.mapper.CreationAssetMapper;
import com.link.linkagent.creator.media.storage.ObjectStorageService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 崩溃留下的 GENERATING 行必须可恢复，不能永久挡住同一份 HTML。 */
class TemplateRegistryRecoveryTest {

    @Test
    void staleGeneratingRowIsFailedAndReopened() {
        var templates = mock(CreationTemplateMapper.class);
        var assets = mock(CreationAssetMapper.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));

        var stale = new CreationTemplate();
        stale.setTemplateId("t1");
        stale.setTaskId("task");
        stale.setOwnerId("default");
        stale.setStoryboardId("board");
        stale.setSceneId("s1");
        stale.setStatus(CreationTemplate.GENERATING);
        stale.setUpdateTime(LocalDateTime.now().minusMinutes(30));
        var reopened = new CreationTemplate();
        reopened.setTemplateId("t1");
        reopened.setStatus(CreationTemplate.GENERATING);
        when(templates.bySpec(anyString(), anyString(), anyString())).thenReturn(Optional.of(stale));
        when(templates.failStaleGenerating(anyString(), any())).thenReturn(1);
        when(templates.reopen("t1")).thenReturn(1);
        when(templates.find("task", "default", "t1")).thenReturn(Optional.of(reopened));

        var registry = new TemplateRegistry(templates, assets, new ObjectMapper(),
                mock(ObjectStorageService.class), manager);
        var slot = registry.acquire("task", "default", "board", 8, "s1", "cache",
                "<html>same</html>", "kit", "v1", "free", 3000, 90, "{}", null,
                "model", "LOOP", null, 0, 0, 0, null);

        assertThat(slot.reused()).isFalse();
        verify(templates).failStaleGenerating(anyString(), any());
        verify(templates).reopen("t1");
    }

    @Test
    void freshGeneratingRowStillRejectsDuplicateSubmit() {
        var templates = mock(CreationTemplateMapper.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        var fresh = new CreationTemplate();
        fresh.setTemplateId("t1");
        fresh.setStatus(CreationTemplate.GENERATING);
        fresh.setUpdateTime(LocalDateTime.now().minusMinutes(1));
        when(templates.bySpec(anyString(), anyString(), anyString())).thenReturn(Optional.of(fresh));

        var registry = new TemplateRegistry(templates, mock(CreationAssetMapper.class), new ObjectMapper(),
                mock(ObjectStorageService.class), manager);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        registry.acquire("task", "default", "board", 8, "s1", "cache",
                                "<html>same</html>", "kit", "v1", "free", 3000, 90, "{}", null,
                                "model", "LOOP", null, 0, 0, 0, null))
                .hasMessageContaining("正在生成");
    }

    @Test
    void regenerateDoesNotHandBackTheCachedVersionOfTheSameInputs() {
        var templates = mock(CreationTemplateMapper.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        // 同一批输入下已经有旧版本：普通点击应当复用，明确点了「重新生成」则不能拿旧的顶替新代码。
        var cached = new CreationTemplate();
        cached.setTemplateId("old");
        cached.setStatus(CreationTemplate.ACCEPTED);
        cached.setVideoAssetId("v1");
        when(templates.bySpec(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(templates.latestByCache(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of(cached));

        var registry = new TemplateRegistry(templates, mock(CreationAssetMapper.class), new ObjectMapper(),
                mock(ObjectStorageService.class), manager);
        var slot = registry.acquire("task", "default", "board", 8, "s1", "cache",
                "<html>new</html>", "kit", "v1", "free", 3000, 90, "{}", null,
                "model", "AGENT", "run", 1, 0, 0, null, false);

        assertThat(slot.reused()).isFalse();
        assertThat(slot.template().getTemplateId()).isNotEqualTo("old");
        verify(templates).insert(any());
    }

    @Test
    void plainGenerateStillReusesTheCachedVersion() {
        var templates = mock(CreationTemplateMapper.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        var cached = new CreationTemplate();
        cached.setTemplateId("old");
        cached.setStatus(CreationTemplate.ACCEPTED);
        cached.setVideoAssetId("v1");
        when(templates.bySpec(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        when(templates.latestByCache(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Optional.of(cached));

        var registry = new TemplateRegistry(templates, mock(CreationAssetMapper.class), new ObjectMapper(),
                mock(ObjectStorageService.class), manager);
        var slot = registry.acquire("task", "default", "board", 8, "s1", "cache",
                "<html>same</html>", "kit", "v1", "free", 3000, 90, "{}", null,
                "model", "LOOP", null, 0, 0, 0, null);

        assertThat(slot.reused()).isTrue();
        assertThat(slot.template().getTemplateId()).isEqualTo("old");
    }
}
