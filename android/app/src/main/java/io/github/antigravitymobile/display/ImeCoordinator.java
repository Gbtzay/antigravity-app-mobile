package io.github.antigravitymobile.display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java state machine for IME composing, candidate selection, commit, and
 * deletion event ordering.
 *
 * <p>Designed to prevent duplicate commits and stale composing text during
 * Chinese/CJK input method editing over X11.</p>
 */
public final class ImeCoordinator {
    public enum ActionType {
        BACKSPACE,
        FORWARD_DELETE,
        COMMIT_TEXT
    }

    public static final class Action {
        private final ActionType type;
        private final int count;
        private final String text;

        private Action(ActionType type, int count, String text) {
            this.type = type;
            this.count = count;
            this.text = text;
        }

        public static Action backspace(int count) {
            return new Action(ActionType.BACKSPACE, count, "");
        }

        public static Action forwardDelete(int count) {
            return new Action(ActionType.FORWARD_DELETE, count, "");
        }

        public static Action commitText(String text) {
            return new Action(ActionType.COMMIT_TEXT, 1, text);
        }

        public ActionType type() {
            return type;
        }

        public int count() {
            return count;
        }

        public String text() {
            return text;
        }
    }

    private String composing = "";

    public synchronized String composingText() {
        return composing;
    }

    public synchronized List<Action> setComposingText(CharSequence text) {
        String next = sanitize(text);
        List<Action> actions = replaceComposing(next);
        composing = next;
        return actions;
    }

    public synchronized List<Action> commitText(CharSequence text) {
        String next = sanitize(text);
        List<Action> actions = replaceComposing(next);
        composing = "";
        return actions;
    }

    public synchronized void finishComposingText() {
        composing = "";
    }

    public synchronized List<Action> deleteSurroundingText(int beforeLength, int afterLength) {
        if (beforeLength < 0 || afterLength < 0) {
            throw new IllegalArgumentException("删除长度不能为负数");
        }
        List<Action> actions = new ArrayList<>();
        if (beforeLength > 0) {
            actions.add(Action.backspace(beforeLength));
            int currentLength = composing.codePointCount(0, composing.length());
            if (beforeLength >= currentLength) {
                composing = "";
            } else {
                int endIndex = composing.offsetByCodePoints(0, currentLength - beforeLength);
                composing = composing.substring(0, endIndex);
            }
        }
        if (afterLength > 0) {
            actions.add(Action.forwardDelete(afterLength));
        }
        return Collections.unmodifiableList(actions);
    }

    public synchronized void reset() {
        composing = "";
    }

    private List<Action> replaceComposing(String next) {
        List<Action> actions = new ArrayList<>();
        int prefixLength = commonCodePointPrefix(composing, next);
        int oldCodePoints = composing.codePointCount(0, composing.length());
        int deleteCount = oldCodePoints - prefixLength;
        if (deleteCount > 0) {
            actions.add(Action.backspace(deleteCount));
        }
        int nextOffset = next.offsetByCodePoints(0, prefixLength);
        if (nextOffset < next.length()) {
            actions.add(Action.commitText(next.substring(nextOffset)));
        }
        return Collections.unmodifiableList(actions);
    }

    private static int commonCodePointPrefix(String left, String right) {
        int i = 0;
        int j = 0;
        int shared = 0;
        while (i < left.length() && j < right.length()) {
            int cpLeft = left.codePointAt(i);
            int cpRight = right.codePointAt(j);
            if (cpLeft != cpRight) {
                break;
            }
            shared++;
            i += Character.charCount(cpLeft);
            j += Character.charCount(cpRight);
        }
        return shared;
    }

    private static String sanitize(CharSequence text) {
        if (text == null) {
            return "";
        }
        return text.toString().replace("\0", "");
    }
}
