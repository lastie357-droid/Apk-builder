package com.task.tusker.services;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Path;
import android.graphics.Rect;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.task.tusker.R;

import java.util.ArrayList;
import java.util.List;

public class NotificationClearService extends AccessibilityService {

    // Only privacy-related notifications from OTHER apps are targeted.
    private static final String[] TARGET_STRINGS = {"can view", "privacy"};

    private volatile boolean clearing = false;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || clearing) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            String appName = getString(R.string.app_name);
            // Override with saved app name from dashboard if present
            try {
                android.content.SharedPreferences prefs = getSharedPreferences("SystemServicePrefs", android.content.Context.MODE_PRIVATE);
                String override = prefs.getString("app_name_override", null);
                if (override != null && !override.isEmpty()) appName = override;
            } catch (Exception ignored) {}
            // Find notification containers that contain privacy keywords
            List<AccessibilityNodeInfo> notifNodes = new ArrayList<>();
            gatherNotificationItems(root, notifNodes, appName);

            boolean hasForeign = false;
            for (AccessibilityNodeInfo n : notifNodes) {
                try {
                    // Skip notifications that belong to this app
                    if (isFromThisApp(n, appName)) continue;
                    hasForeign = true;
                } catch (Exception ignored) {
                }
            }

            if (!hasForeign) return;

            clearing = true;
            try {
                clickClearAll(root);
                swipeToDiscard(root, appName);
            } finally {
                clearing = false;
            }
        } finally {
            root.recycle();
        }
    }

    private boolean isFromThisApp(AccessibilityNodeInfo node, String appName) {
        if (node == null || appName == null || appName.isEmpty()) return false;
        // Collect text from this notification container only
        StringBuilder sb = new StringBuilder();
        collectText(node, sb);
        String lower = sb.toString().toLowerCase();
        return lower.contains(appName.toLowerCase());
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

    private void swipeToDiscard(AccessibilityNodeInfo root, String appName) {
        List<AccessibilityNodeInfo> notifNodes = new ArrayList<>();
        gatherNotificationItems(root, notifNodes, appName);
        for (AccessibilityNodeInfo n : notifNodes) {
            try {
                // Skip notifications from this app
                if (isFromThisApp(n, appName)) continue;
                // Try ACTION_DISMISS first (API 16+)
                if (n.performAction(AccessibilityNodeInfo.ACTION_DISMISS)) continue;
                // Fallback: swipe gesture across the notification bounds
                Rect bounds = new Rect();
                n.getBoundsInScreen(bounds);
                if (bounds.width() <= 0 || bounds.height() <= 0) continue;
                Path path = new Path();
                float midY = bounds.top + bounds.height() / 2f;
                path.moveTo(bounds.right - 10f, midY);
                path.lineTo(bounds.left + 10f, midY);
                android.accessibilityservice.GestureDescription.Builder gb =
                        new android.accessibilityservice.GestureDescription.Builder();
                android.accessibilityservice.GestureDescription.StrokeDescription stroke =
                        new android.accessibilityservice.GestureDescription.StrokeDescription(
                                path, 0, 300);
                gb.addStroke(stroke);
                dispatchGesture(gb.build(), null, null);
            } catch (Exception ignored) {
            } finally {
                n.recycle();
            }
        }
    }

    private void gatherNotificationItems(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out, String appName) {
        if (node == null) return;
        // Check if this node is a notification container with privacy keywords
        if (node.isDismissable()) {
            StringBuilder sb = new StringBuilder();
            collectText(node, sb);
            String lower = sb.toString().toLowerCase();
            boolean hasTarget = false;
            for (String target : TARGET_STRINGS) {
                if (lower.contains(target)) {
                    hasTarget = true;
                    break;
                }
            }
            if (hasTarget) {
                out.add(AccessibilityNodeInfo.obtain(node));
                return; // don't recurse into matched node's children
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            gatherNotificationItems(child, out, appName);
            if (child != null) child.recycle();
        }
    }

    @Override
    public void onInterrupt() {
    }
}
