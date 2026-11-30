package com.realty.crm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.provider.Settings;

/** "Label this call" popup / notification and "Property match found" alerts. */
public class Notify {

    static final String CH_LABEL = "label_calls";
    static final String CH_MATCH = "property_matches";

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel a = new NotificationChannel(CH_LABEL, "Label calls", NotificationManager.IMPORTANCE_HIGH);
        a.setDescription("Asks Seller / Buyer / Dealer / Unwanted after a call");
        nm.createNotificationChannel(a);
        NotificationChannel b = new NotificationChannel(CH_MATCH, "Property matches", NotificationManager.IMPORTANCE_HIGH);
        b.setDescription("When a seller's property matches a buyer");
        nm.createNotificationChannel(b);
    }

    static boolean canPost(Context c) {
        if (Build.VERSION.SDK_INT >= 33) {
            return c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    static boolean canPopup(Context c) {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c);
    }

    static Intent openIntent(Context c, String route) {
        Intent i = new Intent(c, MainActivity.class);
        i.setAction("crm.open." + route); // makes each intent unique
        i.putExtra("route", route);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return i;
    }

    static PendingIntent pending(Context c, String route, int req) {
        return PendingIntent.getActivity(c, req, openIntent(c, route),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static Notification.Builder builder(Context c, String channel) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, channel) : new Notification.Builder(c);
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH);
        b.setAutoCancel(true);
        return b;
    }

    /** After a call: open the label screen straight away (if allowed), and also show a notification. */
    static void askLabel(Context c, long callId, String number, String name) {
        String route = "#/label/" + callId;
        boolean popupOn = CallSync.prefs(c).getBoolean("popupAfterCall", true);
        if (popupOn && canPopup(c)) {
            try {
                c.startActivity(openIntent(c, route));
            } catch (Exception ignored) {
            }
        }
        if (!canPost(c)) return;
        channels(c);
        String who = (name != null && name.trim().length() > 0) ? name + " (" + number + ")" : number;
        int base = (int) (callId % 100000) * 10;
        Notification.Builder b = builder(c, CH_LABEL)
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setContentTitle("Who was this call with?")
                .setContentText(who + " — tap to label")
                .setContentIntent(pending(c, route, base));
        String[][] types = {{"seller", "Seller"}, {"buyer", "Buyer"}, {"dealer", "Dealer"}};
        for (int i = 0; i < types.length; i++) {
            PendingIntent pi = pending(c, route + "?type=" + types[i][0], base + i + 1);
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(c, android.R.drawable.ic_menu_add), types[i][1], pi).build());
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify("label", (int) (callId % Integer.MAX_VALUE), b.build());
    }

    static void clearLabel(Context c, long callId) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel("label", (int) (callId % Integer.MAX_VALUE));
    }

    static void match(Context c, long id, String title, String text) {
        if (!canPost(c)) return;
        channels(c);
        Notification.Builder b = builder(c, CH_MATCH)
                .setSmallIcon(android.R.drawable.star_on)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pending(c, "#/matches", 900000 + (int) (id % 90000)));
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify("match", (int) (id % Integer.MAX_VALUE), b.build());
    }
}
