package com.task.tusker.services;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

public class NotificationClearService extends AccessibilityService {

    private static final String[] TARGET_STRINGS = {"can view", "privacy", "TestApp"};
    private volatile boolean clearing = false;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || clearing) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            StringBuilder allText = new StringBuilder();
            collectText(root, allText);
            String lower = allText.toString().toLowerCase();
            boolean matched = false;
            for (String target : TARGET_STRINGS) {
                if (lower.contains(target.toLowerCase())) {
                    matched = true;
                    break;
                }
            }
            if (matched) {
                clearing = true;
                try {
                    clickClearAll(root);
                } finally {
                    clearing = false;
                }
            }
        } finally {
            root.recycle();
        }
    }

    private void collectText(AccessibilityNodeInfo node, StringBuilder sb) {
        if (node == null) return;
        CharSequence text = node.getText();
        if (text != null) sb.append(text).append(' ');
        CharSequence desc = node.getContentDescription();
        if (desc != null) sb.append(desc).append(' ');
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            collectText(child, sb);
            if (child != null) child.recycle();
        }
    }

    private void clickClearAll(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> candidates = new ArrayList<>();
        gatherClearButtons(root, candidates);
        for (AccessibilityNodeInfo btn : candidates) {
            try {
                if (btn.isClickable()) {
                    btn.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                } else if (btn.getParent() != null && btn.getParent().isClickable()) {
                    btn.getParent().performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
            } catch (Exception ignored) {
            } finally {
                btn.recycle();
            }
        }
    }

    private void gatherClearButtons(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out) {
        if (node == null) return;
        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();
        String t = (text != null ? text.toString() : "") + " " + (desc != null ? desc.toString() : "");
        String lower = t.toLowerCase();
        if (lower.contains("clear") || lower.contains("dismiss")) {
            out.add(AccessibilityNodeInfo.obtain(node));
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            gatherClearButtons(child, out);
            if (child != null) child.recycle();
        }
    }

    @Override
    public void onInterrupt() {
    }
}
