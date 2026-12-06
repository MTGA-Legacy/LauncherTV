/*
 * AirPlay display surface for MTGA LauncherTV.
 * The protocol and renderer implementation is derived from exgota/android-tv-airplay-receiver.
 */
package org.cosinus.launchertv.airplay;

import android.app.Activity;
import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.view.Gravity;

/** Full screen output for AirPlay mirrored video and photos. Back ends the session. */
public final class AirPlayDisplayActivity extends Activity
		implements SurfaceHolder.Callback, VideoRenderer.SizeListener {

	private static AirPlayDisplayActivity current;
	private FrameLayout container;
	private SurfaceView surfaceView;
	private ImageView photoView;
	private TextView pairingPinView;
	private int videoWidth;
	private int videoHeight;

	static void closeIfOpen() {
		if (current != null) {
			current.finish();
		}
	}

	static void refreshPhoto() {
		if (current != null) {
			current.showPhoto();
		}
	}

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
				| WindowManager.LayoutParams.FLAG_FULLSCREEN);
		container = new FrameLayout(this);
		container.setBackgroundColor(Color.BLACK);
		surfaceView = new SurfaceView(this);
		surfaceView.setBackgroundColor(Color.BLACK);
		photoView = new ImageView(this);
		photoView.setBackgroundColor(Color.BLACK);
		photoView.setScaleType(ImageView.ScaleType.FIT_CENTER);
		pairingPinView = new TextView(this);
		pairingPinView.setTextColor(Color.WHITE);
		pairingPinView.setTextSize(30);
		pairingPinView.setGravity(Gravity.CENTER);
		pairingPinView.setBackgroundColor(0xB0000000);
		container.addView(surfaceView, new FrameLayout.LayoutParams(-1, -1));
		container.addView(photoView, new FrameLayout.LayoutParams(-1, -1));
		FrameLayout.LayoutParams pinParameters = new FrameLayout.LayoutParams(-1, -2,
				Gravity.CENTER);
		pinParameters.leftMargin = 80;
		pinParameters.rightMargin = 80;
		container.addView(pairingPinView, pinParameters);
		setContentView(container);
		surfaceView.getHolder().addCallback(this);
		hideSystemUi();
	}

	@Override
	protected void onResume() {
		super.onResume();
		current = this;
		AirPlayReceiverService service = AirPlayReceiverService.instance();
		if (service == null || (!service.isMirroring() && service.currentPhoto() == null
				&& service.currentPairingPin() == null)) {
			finish();
			return;
		}
		service.videoRenderer().setSizeListener(this);
		showPhoto();
	}

	@Override
	protected void onPause() {
		AirPlayReceiverService service = AirPlayReceiverService.instance();
		if (service != null) {
			service.videoRenderer().setSizeListener(null);
		}
		if (current == this) {
			current = null;
		}
		super.onPause();
	}

	@Override
	@SuppressLint("GestureBackNavigation")
	public boolean onKeyDown(int keyCode, KeyEvent event) {
		if (keyCode == KeyEvent.KEYCODE_BACK) {
			AirPlayReceiverService service = AirPlayReceiverService.instance();
			if (service != null) {
				service.disconnectClient();
			}
			finish();
			return true;
		}
		AirPlayReceiverService service = AirPlayReceiverService.instance();
		if (service != null) {
			int command = -1;
			if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) {
				command = 0;
			} else if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
				command = 1;
			} else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
					|| keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
				command = 2;
			} else if (keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
				command = 3;
			} else if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
				command = 4;
			} else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
				command = 5;
			}
			if (command >= 0) {
				service.sendMediaRemoteCommand(command);
				return true;
			}
		}
		return super.onKeyDown(keyCode, event);
	}

	@Override
	public void onWindowFocusChanged(boolean hasFocus) {
		super.onWindowFocusChanged(hasFocus);
		if (hasFocus) {
			hideSystemUi();
		}
	}

	private void hideSystemUi() {
		getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
				| View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
				| View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
	}

	private void showPhoto() {
		AirPlayReceiverService service = AirPlayReceiverService.instance();
		Bitmap photo = service == null ? null : service.currentPhoto();
		String pin = service == null ? null : service.currentPairingPin();
		if (pin != null) {
			pairingPinView.setText("AirPlay PIN\n" + pin);
			pairingPinView.setVisibility(View.VISIBLE);
		} else {
			pairingPinView.setText("");
			pairingPinView.setVisibility(View.GONE);
		}
		if (photo != null) {
			photoView.setImageBitmap(photo);
			photoView.setVisibility(View.VISIBLE);
		} else {
			photoView.setImageDrawable(null);
			photoView.setVisibility(View.GONE);
		}
	}

	@Override
	public void surfaceCreated(SurfaceHolder holder) {
		AirPlayReceiverService service = AirPlayReceiverService.instance();
		if (service != null) {
			service.videoRenderer().setSurface(holder.getSurface());
            service.requestKeyFrame();
		}
	}

	@Override
	public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
	}

	@Override
	public void surfaceDestroyed(SurfaceHolder holder) {
		AirPlayReceiverService service = AirPlayReceiverService.instance();
		if (service != null) {
			service.videoRenderer().setSurface(null);
		}
	}

	@Override
	public void onVideoSize(final int width, final int height) {
		runOnUiThread(new Runnable() {
			@Override
			public void run() {
				videoWidth = width;
				videoHeight = height;
				fitVideo();
			}
		});
	}

	private void fitVideo() {
		int availableWidth = container.getWidth();
		int availableHeight = container.getHeight();
		if (availableWidth == 0 || availableHeight == 0 || videoWidth <= 0 || videoHeight <= 0) {
			return;
		}
		int width = availableWidth;
		int height = (int) ((long) availableWidth * videoHeight / videoWidth);
		if (height > availableHeight) {
			height = availableHeight;
			width = (int) ((long) availableHeight * videoWidth / videoHeight);
		}
		FrameLayout.LayoutParams parameters = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
		parameters.width = width;
		parameters.height = height;
		parameters.leftMargin = (availableWidth - width) / 2;
		parameters.topMargin = (availableHeight - height) / 2;
		surfaceView.setLayoutParams(parameters);
	}
}
