/*
   Print Job Monitor

   Copyright 2026 Ibrahim Sevinc

   This Source Code Form is subject to the terms of the Mozilla Public License, v. 2.0.
   If a copy of the MPL was not distributed with this file, You can obtain one at
   http://mozilla.org/MPL/2.0/.
*/

package com.freerdp.freerdpcore.presentation;

import android.os.Build;
import android.os.FileObserver;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.File;

/**
 * Watches /sdcard/Download for new rdp_print_*.pdf files written by the printer backend.
 * Fires onPrintJobComplete when the file is fully written (CLOSE_WRITE event).
 *
 * FileObserver 是 API 29 才有的，调用方（GlobalApp）已按 SDK_INT >= Q 做了守卫，
 * 这里的 @RequiresApi 让 lint 能顺着守卫确认安全，也挡住未来别处不加判断直接 new。
 */
@RequiresApi(Build.VERSION_CODES.Q)
public class PrintJobMonitor extends FileObserver
{
	public interface Listener
	{
		void onPrintJobComplete(File pdfFile);
	}

	private static final String WATCH_DIR = "/sdcard/Download";
	private static final String PREFIX = "rdp_print_";
	private static final String SUFFIX = ".pdf";

	private final Listener listener;

	public PrintJobMonitor(Listener listener)
	{
		super(new File(WATCH_DIR), CLOSE_WRITE);
		this.listener = listener;
	}

	@Override public void onEvent(int event, @Nullable String path)
	{
		if (path == null)
			return;
		if (!path.startsWith(PREFIX) || !path.endsWith(SUFFIX))
			return;
		listener.onPrintJobComplete(new File(WATCH_DIR, path));
	}
}
