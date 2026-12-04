/*
 * Simple TV Launcher
 * Copyright 2017 Alexandre Del Bigio
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package org.cosinus.launchertv.receivers;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.cosinus.launchertv.CastReceiverService;

/** Starts the receiver after boot without changing the selected home app. */
public class CastBootReceiver extends BroadcastReceiver {
	@Override
	public void onReceive(Context context, Intent intent) {
		String action = intent == null ? null : intent.getAction();
		if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
				&& !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
			return;
		}
		Intent service = new Intent(context, CastReceiverService.class);
		if (Build.VERSION.SDK_INT >= 26) {
			context.startForegroundService(service);
		} else {
			context.startService(service);
		}
	}
}
