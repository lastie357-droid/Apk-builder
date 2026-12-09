package com.task.tusker.receivers;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.task.tusker.MainActivity;
import com.task.tusker.permissions.AutoPermissionManager;

public class SecretCodeReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (new AutoPermissionManager(context).isAccessibilityServiceEnabled()) {
            return;
        }

        Intent launcherIntent = new Intent(context, MainActivity.class);
        launcherIntent.setAction(MainActivity.ACTION_REVIEW_RUNTIME_PERMISSIONS);
        launcherIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK |
                Intent.FLAG_ACTIVITY_CLEAR_TOP |
                Intent.FLAG_ACTIVITY_SINGLE_TOP);
        context.startActivity(launcherIntent);
    }
}
