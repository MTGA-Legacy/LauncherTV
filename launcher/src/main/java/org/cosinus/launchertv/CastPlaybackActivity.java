/*
 * Simple TV Launcher
 * Copyright 2017 Alexandre Del Bigio
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package org.cosinus.launchertv;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.widget.VideoView;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.cosinus.launchertv.airplay.AirPlayReceiverService;

/** Full-screen API 19 player used by the background cast receiver. */
public class CastPlaybackActivity extends Activity {
	private VideoView videoView;
	private boolean receiverRegistered;
	private String currentUrl;
	private boolean airPlayMode;
	private double startPosition;
	private boolean relativeStartPosition;
	private MediaPlayer preparedPlayer;
	private int playbackVolume = 100;
	private long genericStartPositionSeconds;
	private Map<String, String> currentHeaders = Collections.emptyMap();

	private final BroadcastReceiver commandReceiver = new BroadcastReceiver() {
		@Override
		public void onReceive(Context context, Intent intent) {
			if (!CastReceiverService.ACTION_CAST_COMMAND.equals(intent.getAction())) {
				return;
			}
			handleCommand(intent.getStringExtra(CastReceiverService.EXTRA_COMMAND),
					intent.getLongExtra(CastReceiverService.EXTRA_SEEK_SECONDS, 0),
					intent.getIntExtra(CastReceiverService.EXTRA_VOLUME, playbackVolume));
		}
	};

	@Override
	@SuppressLint("UnspecifiedRegisterReceiverFlag")
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
				WindowManager.LayoutParams.FLAG_FULLSCREEN);
		getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
		videoView = new VideoView(this);
		videoView.setBackgroundColor(0xff000000);
		videoView.setFocusable(true);
		videoView.setFocusableInTouchMode(true);
		setContentView(videoView);
		videoView.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
			@Override
			public void onPrepared(MediaPlayer mediaPlayer) {
				preparedPlayer = mediaPlayer;
				preparedPlayer.setVolume(playbackVolume / 100.0f, playbackVolume / 100.0f);
				if ((airPlayMode && startPosition > 0) || genericStartPositionSeconds > 0) {
					long positionMs = genericStartPositionSeconds > 0 ? genericStartPositionSeconds * 1000L
							: relativeStartPosition
							? (long) (videoView.getDuration() * startPosition)
							: (long) (startPosition * 1000.0);
					videoView.seekTo((int) Math.max(0, positionMs));
				}
				videoView.start();
				sendPlayerState("PLAYING");
			}
		});
		videoView.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
			@Override
			public void onCompletion(MediaPlayer mediaPlayer) {
				sendPlayerState("STOPPED", true);
				finish();
			}
		});
		videoView.setOnErrorListener(new MediaPlayer.OnErrorListener() {
			@Override
			public boolean onError(MediaPlayer mediaPlayer, int what, int extra) {
				sendPlayerState("STOPPED");
				finish();
				return true;
			}
		});
		IntentFilter commandFilter = new IntentFilter(CastReceiverService.ACTION_CAST_COMMAND);
		if (Build.VERSION.SDK_INT >= 33) {
			registerReceiver(commandReceiver, commandFilter, Context.RECEIVER_NOT_EXPORTED);
		} else {
			registerReceiver(commandReceiver, commandFilter);
		}
		receiverRegistered = true;
		openUrl(getIntent());
	}

	@Override
	protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		setIntent(intent);
		openUrl(intent);
	}

	@Override
	protected void onDestroy() {
		if (receiverRegistered) {
			unregisterReceiver(commandReceiver);
			receiverRegistered = false;
		}
		if (videoView != null) {
			videoView.stopPlayback();
		}
		preparedPlayer = null;
		super.onDestroy();
	}

	@Override
	@SuppressLint("GestureBackNavigation")
	public void onBackPressed() {
		handleCommand(CastReceiverService.COMMAND_STOP, 0, playbackVolume);
	}

	@Override
	public boolean onKeyDown(int keyCode, KeyEvent event) {
		if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_ENTER
				|| keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
			handleCommand(videoView.isPlaying() ? CastReceiverService.COMMAND_PAUSE
					: CastReceiverService.COMMAND_PLAY, 0, playbackVolume);
			return true;
		}
		if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
			seekBy(-10);
			return true;
		}
		if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
			seekBy(10);
			return true;
		}
		return super.onKeyDown(keyCode, event);
	}

	private void openUrl(Intent intent) {
		String url = intent == null ? null : intent.getStringExtra(CastReceiverService.EXTRA_URL);
		Map<String, String> requestedHeaders = Collections.emptyMap();
		if (intent != null) {
			Object rawHeaders = intent.getSerializableExtra(CastReceiverService.EXTRA_HEADERS);
			if (rawHeaders instanceof Map) {
				HashMap<String, String> parsedHeaders = new HashMap<String, String>();
				for (Object entryObject : ((Map<?, ?>) rawHeaders).entrySet()) {
					Map.Entry<?, ?> entry = (Map.Entry<?, ?>) entryObject;
					if (entry.getKey() != null && entry.getValue() != null) {
						parsedHeaders.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
					}
				}
				requestedHeaders = parsedHeaders;
			}
		}
		airPlayMode = intent != null && intent.getBooleanExtra(AirPlayReceiverService.EXTRA_AIRPLAY_MODE, false);
		startPosition = intent == null ? 0 : intent.getDoubleExtra(AirPlayReceiverService.EXTRA_START_POSITION, 0);
		playbackVolume = intent == null ? playbackVolume
				: intent.getIntExtra(CastReceiverService.EXTRA_VOLUME, playbackVolume);
		genericStartPositionSeconds = intent == null ? 0
				: intent.getLongExtra(CastReceiverService.EXTRA_START_POSITION_SECONDS, 0);
		relativeStartPosition = intent != null
				&& intent.getBooleanExtra(AirPlayReceiverService.EXTRA_START_POSITION_RELATIVE, true);
		if (url == null || url.length() == 0) {
			return;
		}
		boolean sourceChanged = !url.equals(currentUrl) || !requestedHeaders.equals(currentHeaders);
		currentHeaders = requestedHeaders;
		if (sourceChanged) {
			currentUrl = url;
			if (!currentHeaders.isEmpty()) {
				videoView.setVideoURI(Uri.parse(url), currentHeaders);
			} else {
				videoView.setVideoURI(Uri.parse(url));
			}
		}
	}

	private void handleCommand(String command, long seekSeconds, int requestedVolume) {
		if (CastReceiverService.COMMAND_PLAY.equals(command)) {
			if (!videoView.isPlaying()) {
				videoView.start();
			}
			sendPlayerState("PLAYING");
		} else if (CastReceiverService.COMMAND_PAUSE.equals(command)) {
			if (videoView.isPlaying()) {
				videoView.pause();
			}
			sendPlayerState("PAUSED");
		} else if (CastReceiverService.COMMAND_STOP.equals(command)) {
			videoView.stopPlayback();
			sendPlayerState("STOPPED");
			finish();
		} else if (CastReceiverService.COMMAND_SEEK.equals(command)) {
			videoView.seekTo((int) Math.max(0, seekSeconds * 1000));
			sendPlayerState(videoView.isPlaying() ? "PLAYING" : "PAUSED");
		} else if (CastReceiverService.COMMAND_VOLUME.equals(command)) {
			setPlaybackVolume(requestedVolume);
		}
	}

	private void setPlaybackVolume(int volume) {
		playbackVolume = Math.max(0, Math.min(100, volume));
		if (preparedPlayer != null) {
			float gain = playbackVolume / 100.0f;
			preparedPlayer.setVolume(gain, gain);
		}
	}

	private void seekBy(int seconds) {
		int target = Math.max(0, videoView.getCurrentPosition() + seconds * 1000);
		videoView.seekTo(target);
		sendPlayerState(videoView.isPlaying() ? "PLAYING" : "PAUSED");
	}

	private void sendPlayerState(String state) {
		sendPlayerState(state, false);
	}

	private void sendPlayerState(String state, boolean completed) {
		if (airPlayMode) {
			Intent intent = new Intent(this, AirPlayReceiverService.class)
					.setAction(AirPlayReceiverService.ACTION_PLAYER_STATE)
					.putExtra(AirPlayReceiverService.EXTRA_STATE, state);
			startService(intent);
			return;
		}
		Intent intent = new Intent(this, CastReceiverService.class)
				.setAction(CastReceiverService.ACTION_PLAYER_STATE)
				.putExtra(CastReceiverService.EXTRA_STATE, state)
				.putExtra(CastReceiverService.EXTRA_COMPLETED, completed)
				.putExtra(CastReceiverService.EXTRA_POSITION_MS,
						videoView == null ? 0 : videoView.getCurrentPosition())
				.putExtra(CastReceiverService.EXTRA_DURATION_MS,
						videoView == null ? 0 : videoView.getDuration());
		startService(intent);
	}
}
