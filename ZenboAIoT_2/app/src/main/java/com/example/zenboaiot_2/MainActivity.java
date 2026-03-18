package com.example.zenboaiot_2;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.util.Arrays;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.YuvImage;

import com.asus.robotframework.API.RobotAPI;
import com.asus.robotframework.API.RobotCmdState;
import com.asus.robotframework.API.RobotErrorCode;
import com.asus.robotframework.API.RobotFace;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.Socket;

import com.asus.robotframework.API.RobotAPI;
import com.asus.robotframework.API.RobotCallback;
import com.asus.robotframework.API.RobotFace;
import com.microsoft.cognitiveservices.speech.*;
import com.microsoft.cognitiveservices.speech.audio.*;

import java.net.HttpURLConnection;
import java.net.URL;
import java.io.OutputStream;
import org.json.JSONObject;

import android.annotation.SuppressLint;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "ZenboCam";
    private static final int REQ_CAMERA = 100;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder previewRequestBuilder;

    private HandlerThread bgThread;
    private Handler bgHandler;
    private ImageReader imageReader;
    private long lastSendTime = 0;
    private static final long SEND_INTERVAL_MS = 300; // 約 3 FPS
    private RobotAPI robotAPI;
    private Socket socket;
    private DataOutputStream out;
    private long lastYATime = 0;
    private static final long YA_COOLDOWN_MS = 2500; // 2.5 秒
    private SpeechRecognizer speechRecognizer;
    private volatile boolean gestureMode = false;
    private volatile boolean zenboSpeaking = false;

    private volatile boolean ragInFlight = false;
    private long lastChatAt = 0;
    private String lastChatText = "";
    private static final long CHAT_COOLDOWN_MS = 1500;

    enum ZenboMode {
        IDLE,
        GESTURE,
        FOLLOW
    }

    private volatile ZenboMode currentMode = ZenboMode.IDLE;


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.d(TAG, "onCreate()");
        setContentView(R.layout.activity_main);
        robotAPI = new RobotAPI(getApplicationContext(), new RobotCallback() {});
        robotAPI = new RobotAPI(getApplicationContext(), zenboCallback);

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED ||
                ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {

            ActivityCompat.requestPermissions(
                    this,
                    new String[]{
                            Manifest.permission.CAMERA,
                            Manifest.permission.RECORD_AUDIO
                    },
                    REQ_CAMERA
            );
        }

        new Thread(() -> {
            try {
                socket = new Socket("10.18.35.160", 1234);
                out = new DataOutputStream(socket.getOutputStream());
                Log.d(TAG, "Socket connected");
                startCommandReceiver();
            } catch (Exception e) {
                Log.e(TAG, "Socket connect failed", e);
            }
        }).start();
        new Thread(() -> {
            try {
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream())
                );

                String line;
                while ((line = in.readLine()) != null) {
                    Log.d("ZENBO_CMD", "Received: " + line);

                    if (line.equals("YA")) {
                        runOnUiThread(() -> onYAGesture());
                    }
                }
            } catch (Exception e) {
                Log.e("ZENBO_CMD", "Receive error", e);
            }
        }).start();

        //加自己的key
        try {
            SpeechConfig config = SpeechConfig.fromSubscription(
                    "",
                    "eastasia"
            );

            AudioConfig audioInput = AudioConfig.fromDefaultMicrophoneInput();

            speechRecognizer = new SpeechRecognizer(config, audioInput);

            speechRecognizer.canceled.addEventListener((s, e) -> {
                Log.e("SPEECH", "Canceled: " + e.getErrorDetails());
            });

            speechRecognizer.recognized.addEventListener((s, e) -> {
                if (zenboSpeaking) return;
                if (e.getResult().getReason() == ResultReason.RecognizedSpeech) {
                    String text = e.getResult().getText();
                    Log.d("SPEECH", "Heard: " + text);
                    runOnUiThread(() -> handleSpeech(text));
                }
            });

            speechRecognizer.startContinuousRecognitionAsync();

        } catch (Exception ex) {
            Log.e("SPEECH", "Init failed", ex);
        }

    }
    private RobotCallback zenboCallback = new RobotCallback() {
        @Override
        public void onStateChange(int cmd, int serial, RobotErrorCode err_code, RobotCmdState state) {
            super.onStateChange(cmd, serial, err_code, state);

            // 當狀態從 BUSY 變成 IDLE，代表 speak 徹底結束了
            if (state == RobotCmdState.SUCCEED && zenboSpeaking) {
                Log.d("ZENBO", "偵測到 IDLE，說話結束，重新開啟麥克風");

                zenboSpeaking = false;

                // 在這裡安全地重啟麥克風
                try {
                    if (speechRecognizer != null) {
                        speechRecognizer.startContinuousRecognitionAsync();
                    }
                } catch (Exception e) {
                    Log.e("SPEECH", "Restart failed", e);
                }
            }
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        Log.d(TAG, "onResume()");
        startBackgroundThread();
    }

    @Override
    protected void onPause() {
        Log.d(TAG, "onPause()");
        closeCamera();
        stopBackgroundThread();
        super.onPause();
    }

    @SuppressLint("MissingPermission")
    private void openCamera() {
        try {
            CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);

            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "Camera permission not granted");
                return;
            }

            String cameraId = manager.getCameraIdList()[0];
            Log.d(TAG, "openCamera(), id=" + cameraId);

            manager.openCamera(cameraId, cameraStateCallback, bgHandler);

        } catch (Exception e) {
            Log.e(TAG, "openCamera failed", e);
        }
    }

    private final CameraDevice.StateCallback cameraStateCallback =
            new CameraDevice.StateCallback() {

                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    Log.d(TAG, "Camera opened");
                    cameraDevice = camera;
                    startPreview();
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    Log.e(TAG, "Camera error=" + error);
                    camera.close();
                    cameraDevice = null;
                }
            };
    private void zenboSpeak(String text) {
        try {
            // 標記正在說話，防止 handleSpeech 重複觸發
            zenboSpeaking = true;

            // 1. 先停掉 Azure Speech 麥克風監聽
            if (speechRecognizer != null) {
                speechRecognizer.stopContinuousRecognitionAsync();
            }

            // 2. 讓 Zenbo 說話
            robotAPI.robot.speak(text);

            // --- 刪除原本的 new Handler().postDelayed(...) ---
            // 接下來的重啟動作，會由上面的 zenboCallback 自動接手

        } catch (Exception e) {
            Log.e("ZENBO", "Speak failed", e);
            zenboSpeaking = false; // 失敗了也要設回 false
        }
    }

    private void startPreview() {
        try {
            if (cameraDevice == null) {
                Log.e(TAG, "startPreview: cameraDevice null");
                return;
            }

            // ===== ImageReader only =====
            imageReader = ImageReader.newInstance(
                    640, 480,
                    ImageFormat.YUV_420_888,
                    2
            );
            imageReader.setOnImageAvailableListener(
                    imageAvailableListener,
                    bgHandler
            );

            previewRequestBuilder =
                    cameraDevice.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW);
            previewRequestBuilder.addTarget(imageReader.getSurface());

            cameraDevice.createCaptureSession(
                    Arrays.asList(imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {

                        @Override
                        public void onConfigured(
                                @NonNull CameraCaptureSession session) {
                            captureSession = session;
                            try {
                                captureSession.setRepeatingRequest(
                                        previewRequestBuilder.build(),
                                        null,
                                        bgHandler
                                );
                                Log.d(TAG, "ImageReader capture started (no preview)");
                            } catch (CameraAccessException e) {
                                Log.e(TAG, "setRepeatingRequest failed", e);
                            }
                        }

                        @Override
                        public void onConfigureFailed(
                                @NonNull CameraCaptureSession session) {
                            Log.e(TAG, "CaptureSession configure failed");
                        }
                    },
                    bgHandler
            );

        } catch (Exception e) {
            Log.e(TAG, "startPreview error", e);
        }
    }
    private final ImageReader.OnImageAvailableListener imageAvailableListener =
            reader -> {
                Image image = reader.acquireLatestImage();
                if (image == null) return;

                long now = System.currentTimeMillis();
                if (now - lastSendTime < SEND_INTERVAL_MS) {
                    image.close();
                    return;
                }
                lastSendTime = now;

                if (currentMode != ZenboMode.GESTURE) {
                    image.close();
                    return;
                }

                Bitmap bitmap = yuvToBitmap(image);

                Log.d(TAG, "Send frame: " +
                        bitmap.getWidth() + "x" + bitmap.getHeight());

                sendBitmapToServer(bitmap);

                image.close();
            };


    private void closeCamera() {
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "closeCamera error", e);
        }
    }
    private void startBackgroundThread() {
        bgThread = new HandlerThread("CameraBG");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (bgThread != null) {
            bgThread.quitSafely();
            try {
                bgThread.join();
            } catch (InterruptedException ignored) {}
            bgThread = null;
            bgHandler = null;
        }
    }
    private byte[] yuv420ToNV21(Image image) {
        int width = image.getWidth();
        int height = image.getHeight();

        ByteBuffer yBuffer = image.getPlanes()[0].getBuffer();
        ByteBuffer uBuffer = image.getPlanes()[1].getBuffer();
        ByteBuffer vBuffer = image.getPlanes()[2].getBuffer();

        int ySize = yBuffer.remaining();
        int uSize = uBuffer.remaining();
        int vSize = vBuffer.remaining();

        byte[] nv21 = new byte[ySize + uSize + vSize];

        // Y
        yBuffer.get(nv21, 0, ySize);
        // VU (注意順序)
        vBuffer.get(nv21, ySize, vSize);
        uBuffer.get(nv21, ySize + vSize, uSize);

        return nv21;
    }

    private Bitmap yuvToBitmap(Image image) {
        byte[] nv21 = yuv420ToNV21(image);

        YuvImage yuvImage = new YuvImage(
                nv21,
                ImageFormat.NV21,
                image.getWidth(),
                image.getHeight(),
                null
        );

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        yuvImage.compressToJpeg(
                new Rect(0, 0, image.getWidth(), image.getHeight()),
                70,   // 壓縮品質，70 很夠用
                out
        );

        byte[] jpegBytes = out.toByteArray();
        return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length);
    }

    private void sendBitmapToServer(Bitmap bitmap) {
        if (out == null) return;

        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 70, baos);
            byte[] jpegBytes = baos.toByteArray();

            synchronized (out) {
                out.writeInt(jpegBytes.length); // 先送長度
                out.write(jpegBytes);           // 再送內容
                out.flush();
            }

            Log.d(TAG, "Sent image: " + jpegBytes.length + " bytes");

        } catch (Exception e) {
            Log.e(TAG, "Send image failed", e);
        }
    }
    private void onYAGesture() {
        long now = System.currentTimeMillis();

        if (now - lastYATime < YA_COOLDOWN_MS) {
            Log.d("ZENBO", "YA ignored (cooldown)");
            return;
        }

        lastYATime = now;

        Log.d("ZENBO", "YA accepted");

        robotAPI.robot.setExpression(RobotFace.HAPPY);
        zenboSpeak("耶！發生什麼好事了?還是需要幫你拍張照嗎?");
    }
    private void onGunGesture() {
        robotAPI.robot.setExpression(RobotFace.SHOCKED);
        zenboSpeak("啊！不要開槍，我把所有的錢都給你。");
    }
    private void startCommandReceiver() {
        new Thread(() -> {
            try {
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream())
                );

                String line;
                while ((line = in.readLine()) != null) {
                    Log.d("ZENBO_CMD", "Received: " + line);

                    if (line.equals("YA")) {
                        runOnUiThread(this::onYAGesture);
                    }
                    else if (line.equals("GUN")) {
                        runOnUiThread(this::onGunGesture);
                    }

                }
            } catch (Exception e) {
                Log.e("ZENBO_CMD", "Receive error", e);
            }
        }).start();
    }
    private void handleSpeech(String text) {
        text = text.toLowerCase();

        if (text.contains("look at me")) {
            startGestureMode();

            runOnUiThread(() -> {
                startBackgroundThread();
                openCamera();
            });
        }
        else if (text.contains("attention")) {
//            startFollowMode();
        }
        else if(text.contains("stop")){
            stopGestureMode();
        }
        else {
            String clean = text == null ? "" : text.trim();
            if (clean.isEmpty()) return;              // ✅ 空字串不送
            if (clean.length() < 2) return;           // ✅ 太短不送（可調）

            long now = System.currentTimeMillis();

            // ✅ 1.5 秒內不重複送
            if (now - lastChatAt < CHAT_COOLDOWN_MS) return;

            // ✅ 同一句重複出現就丟掉（避免回音/噪音重覆）
            if (clean.equals(lastChatText)) return;

            // ✅ 上一次還在等回覆就不送（避免同時多發）
            if (ragInFlight) return;

            ragInFlight = true;
            lastChatAt = now;
            lastChatText = clean;

            sendToRAGServer(clean);
        }
    }
    private void startGestureMode() {
        if (currentMode == ZenboMode.GESTURE) return;

        Log.d("ZENBO", "Gesture mode ON");
        currentMode = ZenboMode.GESTURE;

        // 延遲 300ms 再開 camera
        new Handler().postDelayed(() -> {
            startBackgroundThread();
            openCamera();
        }, 300);
        zenboSpeak("OK, what are you gonna do?");
    }

    private void stopGestureMode() {
        if (currentMode != ZenboMode.GESTURE) return;

        Log.d("ZENBO", "Gesture mode OFF");

        currentMode = ZenboMode.IDLE;
        closeCamera();
        zenboSpeak("OK, I will stop.");
    }
    private void sendToRAGServer(String text) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                String serverIp = "10.18.35.160";
                int port = 8000;

                URL url = new URL("http://" + serverIp + ":" + port + "/chat");
                Log.d("RAG", "Request URL = " + url);

                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setDoOutput(true);

                JSONObject body = new JSONObject();
                body.put("user_id", "willy");
                body.put("text", text);

                byte[] input = body.toString().getBytes("UTF-8");
                OutputStream os = conn.getOutputStream();
                os.write(input);
                os.flush();
                os.close();

                int code = conn.getResponseCode();
                Log.d("RAG", "HTTP code = " + code);

                BufferedReader br;
                if (code >= 200 && code < 300) {
                    br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), "UTF-8")
                    );
                } else {
                    br = new BufferedReader(
                            new InputStreamReader(conn.getErrorStream(), "UTF-8")
                    );
                }

                StringBuilder response = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) {
                    response.append(line);
                }
                br.close();

                Log.d("RAG", "Raw response = " + response);

                if (code != 200) {
                    ragInFlight = false;
                    return;
                }

                JSONObject json = new JSONObject(response.toString());
                String reply = json.getString("reply");
                Log.d("RAG", "Reply = " + reply);

                runOnUiThread(() -> {
                    ragInFlight = false;
                    zenboSpeak(reply);
                });

            } catch (Exception e) {
                Log.e("RAG", "sendToRAGServer failed", e);
                runOnUiThread(() -> {
                    ragInFlight = false;
                    zenboSpeak("對不起，我連不上智慧伺服器。");
                });
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

}
