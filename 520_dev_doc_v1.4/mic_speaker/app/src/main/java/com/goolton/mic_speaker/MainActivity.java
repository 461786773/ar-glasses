package com.goolton.mic_speaker;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import android.Manifest;
import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {
    private Button btn_record;
    private Button btn_play;
    private TextView tv_status;
//    private SeekBar seekBar;
    private String TAG = "MainActivity";

    private static final int RECORD_AUDIO_PERMISSION_REQUEST_CODE = 1;
    private boolean isRecording = false;
    private boolean isPlaying = false;
    private String recordingFilePath;
    private MediaRecorder mediaRecorder;
    private MediaPlayer mediaPlayer;
    private Handler handler;
//    private Runnable updateSeekBarRunnable;
    private Runnable stopRecordingRunnable;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });

        btn_record = findViewById(R.id.btn_record);
        btn_play = findViewById(R.id.btn_play);
        tv_status = findViewById(R.id.tv_status);
//        seekBar = findViewById(R.id.seekBar);

        // 初始化Handler和Runnable
        handler = new Handler(Looper.getMainLooper());
        stopRecordingRunnable = this::stopRecording;

        // 设置按钮点击监听器
        btn_record.setOnClickListener(v -> recordSound());
        btn_play.setOnClickListener(v -> playSound());

        // 请求录音权限
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    RECORD_AUDIO_PERMISSION_REQUEST_CODE);
        }

        getWindow().getDecorView().setFocusableInTouchMode(true);
        getWindow().getDecorView().requestFocus();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == RECORD_AUDIO_PERMISSION_REQUEST_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Log.i(TAG, "录音权限已授予");
                Toast.makeText(this, "录音权限已获取", Toast.LENGTH_SHORT).show();
            } else {
                Log.i(TAG, "录音权限被拒绝");
                Toast.makeText(this, "需要录音权限才能使用此功能", Toast.LENGTH_SHORT).show();
                btn_record.setEnabled(false);
            }
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (btn_record.isFocused()) {
                btn_play.requestFocus();
                return true;
            } else {
                btn_record.requestFocus();
                return true;
            }
        }

        if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (btn_play.isFocused()) {
                btn_record.requestFocus();
                return true;
            } else {
                btn_play.requestFocus();
                return true;
            }
        }

        if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER && event.getAction() == KeyEvent.ACTION_DOWN) {
            if (btn_play.isFocused()) {
                playSound();
                return true;
            } else if (btn_record.isFocused()) {
                recordSound();
                return true;
            }
        }

        Log.d(TAG, "dispatchKeyEvent: keyCode = " + event.getKeyCode());
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 确保资源被释放
        stopRecording();
        stopPlaying();
        if (handler != null) {
//            handler.removeCallbacks(updateSeekBarRunnable);
            handler.removeCallbacks(stopRecordingRunnable);
        }
    }

    // ... 已有代码 ...
    void playSound() {
        if (isPlaying) {
            stopPlaying();
            return;
        }
        if (recordingFilePath == null || !new File(recordingFilePath).exists()) {
            Toast.makeText(this, "没有可播放的录音文件", Toast.LENGTH_SHORT).show();
            return;
        }
        try {

            AudioManager audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            int currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            Log.d(TAG, "Current volume: " + currentVolume + " / " + maxVolume);

            mediaPlayer = new MediaPlayer();
            // 设置音频流类型为媒体流
            mediaPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mediaPlayer.setDataSource(recordingFilePath);
            mediaPlayer.prepare();

            // 更新UI显示播放状态
            updatePlayingUI(true);

            // 开始播放
            mediaPlayer.start();

            // 设置播放完成监听器
            mediaPlayer.setOnCompletionListener(mp -> {
                stopPlaying();
                Toast.makeText(MainActivity.this, "播放完成", Toast.LENGTH_SHORT).show();
            });

            // 开始更新进度条
            Log.i(TAG, "playSound: 开始播放录音文件");

        } catch (IOException e) {
            Log.e(TAG, "playSound: 播放录音文件失败", e);
            Toast.makeText(this, "播放录音文件失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            stopPlaying();
        }
    }
// ... 已有代码 ...
    private void stopPlaying() {
        if (mediaPlayer != null) {
            mediaPlayer.release();
            mediaPlayer = null;
            isPlaying = false;
            updatePlayingUI(false);
        }
    }

    private String formatTime(int millis) {
        SimpleDateFormat dateFormat = new SimpleDateFormat("mm:ss", Locale.getDefault());
        return dateFormat.format(new Date(millis));
    }

    void recordSound() {
        // 检查权限
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "recordSound: 录音权限未授予");
            Toast.makeText(this, "请先授予录音权限", Toast.LENGTH_SHORT).show();
            return;
        }

        // 如果正在播放，先停止播放
        if (isPlaying) {
            stopPlaying();
        }

        if (isRecording) {
            stopRecording();
            return;
        }

        try {
            // 创建唯一的文件名
            String fileName = "recording_" + System.currentTimeMillis() + ".mp4";
            // 使用通用的外部存储目录
            File storageDir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
            Log.i(TAG, "storageDir: " + storageDir);

            if (storageDir == null || !storageDir.exists()) {
                Log.e(TAG, "recordSound: 存储目录不存在或不可用");
                Toast.makeText(this, "存储目录不可用", Toast.LENGTH_SHORT).show();
                return;
            }

            File audioFile = new File(storageDir, fileName);
            recordingFilePath = audioFile.getAbsolutePath();

            // 初始化MediaRecorder
            mediaRecorder = new MediaRecorder();
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION);
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            mediaRecorder.setAudioSamplingRate(44100); // 提高采样率
            mediaRecorder.setAudioEncodingBitRate(8_000_000); // 提高比特率
            mediaRecorder.setOutputFile(recordingFilePath);


            // 准备录制
            mediaRecorder.prepare();
            mediaRecorder.start();
            isRecording = true;

            Log.i(TAG, "recordSound: 开始录音，文件路径: " + recordingFilePath);

            // 更新UI显示录音状态
            updateRecordingUI(true);

            // 设置5秒后自动停止录音
            handler.postDelayed(stopRecordingRunnable, 5000);

        } catch (IOException | IllegalStateException e) {
            Log.e(TAG, "recordSound: 录音初始化失败", e);
            Toast.makeText(this, "录音失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            resetRecordingState();
        }
    }

    // 停止录音方法
    private void stopRecording() {
        if (mediaRecorder != null) {
            try {
                mediaRecorder.stop();
                Log.i(TAG, "录音已停止");
                Toast.makeText(this, "录音已保存到: " + recordingFilePath, Toast.LENGTH_SHORT).show();
            } catch (RuntimeException e) {
                Log.e(TAG, "停止录音失败", e);
                Toast.makeText(this, "保存录音失败", Toast.LENGTH_SHORT).show();
            } finally {
                mediaRecorder.release();
                mediaRecorder = null;
                isRecording = false;
                updateRecordingUI(false);
                handler.removeCallbacks(stopRecordingRunnable);
            }
        }
    }

    // 重置录音状态
    private void resetRecordingState() {
        if (mediaRecorder != null) {
            try {
                mediaRecorder.release();
            } catch (Exception e) {
                Log.e(TAG, "释放 MediaRecorder 失败", e);
            }
            mediaRecorder = null;
        }
        isRecording = false;
        updateRecordingUI(false);
        handler.removeCallbacks(stopRecordingRunnable);
    }

    // 更新UI显示录音状态
    private void updateRecordingUI(boolean isRecording) {
        this.isRecording = isRecording;
        btn_record.setText(isRecording ? "停止录音" : "开始录音");
        btn_record.setBackgroundColor(
                isRecording ?
                        ContextCompat.getColor(this, android.R.color.holo_red_dark) :
                        ContextCompat.getColor(this, android.R.color.holo_blue_dark)
        );
        btn_play.setEnabled(!isRecording);

        if (isRecording) {
            tv_status.setText("录音中...");
        } else {
            tv_status.setText("准备就绪");
        }
    }

    // 更新UI显示播放状态
    private void updatePlayingUI(boolean isPlaying) {
        this.isPlaying = isPlaying;
        btn_play.setText(isPlaying ? "停止播放" : "开始播放");
        btn_play.setBackgroundColor(
                isPlaying ?
                        ContextCompat.getColor(this, android.R.color.holo_red_dark) :
                        ContextCompat.getColor(this, android.R.color.holo_blue_dark)
        );
        btn_record.setEnabled(!isPlaying);

        if (isPlaying) {
            tv_status.setText("播放中: 00:00 / " + formatTime(mediaPlayer.getDuration()));
        } else {
            tv_status.setText("准备就绪");
        }
    }
}