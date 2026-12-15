package com.haha.myapplication;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "Audio48kDemo";

    // 强制使用48kHz采样率
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;

    private AudioRecord audioRecord;
    private boolean isRecording = false;
    private Button btnRecord, btnStop;
    private TextView tvStatus;
    private File audioFile;

    private static final int REQUEST_RECORD_AUDIO_PERMISSION = 200;
    private String[] permissions = {Manifest.permission.RECORD_AUDIO};

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        initViews();
        checkPermissions();
        createAudioFile();

        Log.i(TAG, "48kHz录音Demo已启动");
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        Log.i("lijunwei 11 ","key code "+event.getKeyCode());
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        Log.i("lijunwei 22 ","key code "+event.getKeyCode());
        switch (keyCode){
            case KeyEvent.KEYCODE_ENTER:
                Log.i("lijunwei","enter");
        }

        return super.onKeyDown(keyCode, event);

    }

    private void initViews() {
        btnRecord = findViewById(R.id.btn_record);
        btnStop = findViewById(R.id.btn_stop);
        tvStatus = findViewById(R.id.tv_status);

        btnRecord.setOnClickListener(v -> startRecording());
        btnStop.setOnClickListener(v -> stopRecording());
        btnStop.setEnabled(false);

        tvStatus.setText("准备录制48kHz音频");
    }

    private void checkPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, permissions, REQUEST_RECORD_AUDIO_PERMISSION);
        }
    }

    private void createAudioFile() {
        try {
            String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
            File storageDir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);

            audioFile = new File(storageDir, "audio_48k_" + timeStamp + ".pcm");

            if (!storageDir.exists()) {
                storageDir.mkdirs();
            }

            Log.i(TAG, "音频文件路径: " + audioFile.getAbsolutePath());

        } catch (Exception e) {
            Log.e(TAG, "创建音频文件失败", e);
            Toast.makeText(this, "无法创建音频文件", Toast.LENGTH_SHORT).show();
        }
    }

    private void startRecording() {
        if (!checkPermissionGranted()) {
            Toast.makeText(this, "需要录音权限", Toast.LENGTH_SHORT).show();
            return;
        }

        // 计算缓冲区大小
        int bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT);
        if (bufferSize == AudioRecord.ERROR || bufferSize == AudioRecord.ERROR_BAD_VALUE) {
            bufferSize = SAMPLE_RATE * 2; // 默认2秒缓冲区
        }

        Log.i(TAG, "缓冲区大小: " + bufferSize + " bytes");

        try {
            // 创建AudioRecord实例
            audioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize
            );

            // 检查AudioRecord状态
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioRecord初始化失败");
            }

            // 开始录音
            audioRecord.startRecording();
            isRecording = true;

            updateUI(true);
            startRecordingThread();

            Log.i(TAG, "开始录制48kHz音频，采样率: " + SAMPLE_RATE + "Hz");
            Toast.makeText(this, "开始录制48kHz音频", Toast.LENGTH_SHORT).show();

        } catch (Exception e) {
            Log.e(TAG, "录音启动失败", e);
            Toast.makeText(this, "录音启动失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
            resetRecording();
        }
    }

    private void startRecordingThread() {
        new Thread(() -> {
            FileOutputStream fos = null;

            try {
                fos = new FileOutputStream(audioFile);
                byte[] buffer = new byte[4096]; // 4KB缓冲区
                int totalBytes = 0;
                long startTime = System.currentTimeMillis();

                Log.i(TAG, "录音线程开始");

                while (isRecording) {
                    int bytesRead = audioRecord.read(buffer, 0, buffer.length);

                    if (bytesRead > 0) {
                        fos.write(buffer, 0, bytesRead);
                        totalBytes += bytesRead;

                        // 每1MB打印一次日志
                        if (totalBytes % (1024 * 1024) < 4096) {
                            long elapsed = System.currentTimeMillis() - startTime;
                            double dataRate = (totalBytes / 1024.0) / (elapsed / 1000.0); // KB/s
                            Log.i(TAG, String.format("已录制: %.1fMB, 数据率: %.1fKB/s",
                                    totalBytes / (1024.0 * 1024.0), dataRate));
                        }
                    } else if (bytesRead == AudioRecord.ERROR_INVALID_OPERATION) {
                        Log.e(TAG, "ERROR_INVALID_OPERATION");
                        break;
                    } else if (bytesRead == AudioRecord.ERROR_BAD_VALUE) {
                        Log.e(TAG, "ERROR_BAD_VALUE");
                        break;
                    } else if (bytesRead == AudioRecord.ERROR) {
                        Log.e(TAG, "ERROR");
                        break;
                    }
                }

                long endTime = System.currentTimeMillis();
                double duration = (endTime - startTime) / 1000.0;
                Log.i(TAG, String.format("录音完成: %.1f秒, %.1fMB", duration, totalBytes / (1024.0 * 1024.0)));

            } catch (IOException e) {
                Log.e(TAG, "录音文件写入错误", e);
                runOnUiThread(() ->
                        Toast.makeText(this, "录音文件写入失败", Toast.LENGTH_SHORT).show()
                );
            } finally {
                try {
                    if (fos != null) {
                        fos.close();
                        Log.i(TAG, "文件流已关闭");
                    }
                } catch (IOException e) {
                    Log.e(TAG, "关闭文件流错误", e);
                }
            }
        }).start();
    }

    private void stopRecording() {
        Log.i(TAG, "停止录音");
        isRecording = false;

        if (audioRecord != null) {
            try {
                if (audioRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop();
                    Log.i(TAG, "AudioRecord已停止");
                }
                audioRecord.release();
                audioRecord = null;
                Log.i(TAG, "AudioRecord已释放");
            } catch (Exception e) {
                Log.e(TAG, "停止录音时出错", e);
            }
        }

        updateUI(false);

        String fileInfo = "录音完成!\n文件: " + audioFile.getName() +
                "\n路径: " + audioFile.getAbsolutePath() +
                "\n采样率: 48000Hz";

        Log.i(TAG, fileInfo);
        Toast.makeText(this, fileInfo, Toast.LENGTH_LONG).show();

        // 创建新文件准备下次录音
        createAudioFile();
    }

    private void resetRecording() {
        isRecording = false;
        if (audioRecord != null) {
            audioRecord.release();
            audioRecord = null;
        }
        updateUI(false);
    }

    private void updateUI(boolean recording) {
        runOnUiThread(() -> {
            if (recording) {
                tvStatus.setText("录制中 - 48000Hz 单声道 16位PCM");
                btnRecord.setEnabled(false);
                btnStop.setEnabled(true);
            } else {
                tvStatus.setText("准备录制48kHz音频");
                btnRecord.setEnabled(true);
                btnStop.setEnabled(false);
            }
        });
    }

    private boolean checkPermissionGranted() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_RECORD_AUDIO_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "录音权限已授予", Toast.LENGTH_SHORT).show();
                Log.i(TAG, "录音权限已授予");
            } else {
                Toast.makeText(this, "需要录音权限才能使用此功能", Toast.LENGTH_LONG).show();
                Log.w(TAG, "录音权限被拒绝");
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (isRecording) {
            stopRecording();
        }
        Log.i(TAG, "Activity销毁");
    }
}