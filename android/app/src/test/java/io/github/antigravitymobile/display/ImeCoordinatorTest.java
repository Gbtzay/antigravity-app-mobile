package io.github.antigravitymobile.display;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class ImeCoordinatorTest {
    @Test
    public void replacesChineseComposingTextWithCandidateWithoutDuplication() {
        ImeCoordinator coordinator = new ImeCoordinator();

        List<ImeCoordinator.Action> first = coordinator.setComposingText("ni");
        assertEquals(1, first.size());
        assertEquals(ImeCoordinator.ActionType.COMMIT_TEXT, first.get(0).type());
        assertEquals("ni", first.get(0).text());

        List<ImeCoordinator.Action> extend = coordinator.setComposingText("nihao");
        assertEquals(1, extend.size());
        assertEquals(ImeCoordinator.ActionType.COMMIT_TEXT, extend.get(0).type());
        assertEquals("hao", extend.get(0).text());

        List<ImeCoordinator.Action> commit = coordinator.commitText("你好");
        assertEquals(2, commit.size());
        assertEquals(ImeCoordinator.ActionType.BACKSPACE, commit.get(0).type());
        assertEquals(5, commit.get(0).count());
        assertEquals(ImeCoordinator.ActionType.COMMIT_TEXT, commit.get(1).type());
        assertEquals("你好", commit.get(1).text());
        assertEquals("", coordinator.composingText());

        // Subsequent commit does not delete already-committed text.
        List<ImeCoordinator.Action> next = coordinator.commitText("世界");
        assertEquals(1, next.size());
        assertEquals(ImeCoordinator.ActionType.COMMIT_TEXT, next.get(0).type());
        assertEquals("世界", next.get(0).text());
    }

    @Test
    public void deleteSurroundingUpdatesComposingAndEmitsDeleteOrder() {
        ImeCoordinator coordinator = new ImeCoordinator();
        coordinator.setComposingText("测试文字");

        List<ImeCoordinator.Action> actions = coordinator.deleteSurroundingText(2, 1);
        assertEquals(2, actions.size());
        assertEquals(ImeCoordinator.ActionType.BACKSPACE, actions.get(0).type());
        assertEquals(2, actions.get(0).count());
        assertEquals(ImeCoordinator.ActionType.FORWARD_DELETE, actions.get(1).type());
        assertEquals(1, actions.get(1).count());
        assertEquals("测试", coordinator.composingText());
    }

    @Test
    public void finishComposingClearsComposingStateWithoutEmittingEvents() {
        ImeCoordinator coordinator = new ImeCoordinator();
        coordinator.setComposingText("abc");
        coordinator.finishComposingText();
        assertTrue(coordinator.composingText().isEmpty());
    }
}
