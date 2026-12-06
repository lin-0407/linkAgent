package com.link.linkagent.creator.creation.template.animation;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补丁必须「要么整体生效，要么什么都不改」。
 *
 * <p>这些用例覆盖真实踩过的坑：模型给出重复片段、两段替换互相重叠、old 在文件里出现多次。
 * 任何一种被放过去，改的都可能不是模型想改的位置，而错位的 HTML 仍然能渲染。
 */
class AnimationRevisionServiceTest {

    private static final String BASE = """
            <html><body>
              <div id="a" style="left: 620px; top: 268px;">A</div>
              <div id="b" style="left: 80px;">B</div>
            </body></html>
            """;

    @Test
    void appliesAllEditsAtomicallyFromBackToFront() {
        var result = AnimationRevisionService.apply(BASE, List.of(
                new AnimationRevisionService.Edit("left: 620px; top: 268px;", "left: 580px; top: 268px;"),
                new AnimationRevisionService.Edit("left: 80px;", "left: 96px;")), 12, 65536);
        assertTrue(result.ok());
        assertEquals(2, result.applied());
        assertTrue(result.source().contains("left: 580px; top: 268px;"));
        assertTrue(result.source().contains("left: 96px;"));
        // 前面的替换不会影响后面已定位的坐标：两次都改在各自的元素上。
        assertFalse(result.source().contains("left: 620px"));
        assertFalse(result.source().contains("left: 80px;"));
    }

    @Test
    void rejectsAmbiguousEditInsteadOfGuessing() {
        var result = AnimationRevisionService.apply(BASE,
                List.of(new AnimationRevisionService.Edit("<div", "<section")), 12, 65536);
        assertFalse(result.ok());
        assertEquals("PATCH_NOT_UNIQUE", result.code());
    }

    @Test
    void rejectsMissingFragment() {
        var result = AnimationRevisionService.apply(BASE,
                List.of(new AnimationRevisionService.Edit("left: 999px;", "left: 1px;")), 12, 65536);
        assertEquals("PATCH_NOT_FOUND", result.code());
    }

    @Test
    void rejectsOverlappingRanges() {
        var result = AnimationRevisionService.apply(BASE, List.of(
                new AnimationRevisionService.Edit("left: 620px; top: 268px;", "x"),
                new AnimationRevisionService.Edit("top: 268px;", "y")), 12, 65536);
        assertEquals("PATCH_OVERLAP", result.code());
    }

    @Test
    void rejectsNoOpPatchSoRetriesCannotBurnBudget() {
        var result = AnimationRevisionService.apply(BASE,
                List.of(new AnimationRevisionService.Edit("left: 80px;", "left: 80px;")), 12, 65536);
        assertEquals("NO_CHANGE", result.code());
    }

    @Test
    void enforcesEditCountAndVolumeLimits() {
        assertEquals("PATCH_TOO_LARGE", AnimationRevisionService.apply(BASE,
                List.of(new AnimationRevisionService.Edit("A", "B"),
                        new AnimationRevisionService.Edit("B", "C")), 1, 65536).code());
        assertEquals("PATCH_TOO_LARGE", AnimationRevisionService.apply(BASE,
                List.of(new AnimationRevisionService.Edit("left: 80px;", "x".repeat(200))), 12, 50).code());
    }

    @Test
    void rejectsEmptyEditAndEmptyBase() {
        assertEquals("EMPTY_PATCH", AnimationRevisionService.apply(BASE, List.of(), 12, 65536).code());
        assertEquals("PATCH_INVALID", AnimationRevisionService.apply(BASE,
                List.of(new AnimationRevisionService.Edit("", "x")), 12, 65536).code());
        assertEquals("NO_BASE", AnimationRevisionService.apply("", List.of(
                new AnimationRevisionService.Edit("a", "b")), 12, 65536).code());
    }
}
