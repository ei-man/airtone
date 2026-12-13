package com.airtone.test;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/** A separate music app for tools/e2e/playback.py. The pitch identifies a position in the loop. */
public final class TestMusic extends Activity {
    private AudioTrack track;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        int rate = 48000;
        int startHz = getPackageName().endsWith(".high") ? 1800 : 400;
        short[] loop = new short[rate * 4];
        for (int i = 0; i < loop.length; i++) {
            double seconds = (double) i / rate;
            loop[i] = (short) (1600 * Math.sin(2 * Math.PI * seconds * (startHz + 100 * seconds)));
        }
        track = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(loop.length * 2)
            .build();
        track.write(loop, 0, loop.length);
        track.setLoopPoints(0, loop.length, -1);
        track.play();

        TextView status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(20);
        status.setText("Playing test audio");
        setContentView(status);
    }

    @Override public void onDestroy() {
        track.release();
        super.onDestroy();
    }
}
