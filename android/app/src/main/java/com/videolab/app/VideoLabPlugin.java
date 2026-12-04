package com.videolab.app;

import android.os.Environment;
import android.util.Base64;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.JSObject;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.ReturnCode;
import com.arthenica.ffmpegkit.Statistics;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

@CapacitorPlugin(name = "VideoLab")
public class VideoLabPlugin extends Plugin {
    private long lastProgressNotifyMs = 0;
    private int lastNotifiedProgress = -1;

    private File inputFile;
    private FileOutputStream inputStream;
    private long receivedBytes = 0;
    private volatile long activeSessionId = -1;

    @PluginMethod
    public synchronized void beginImport(PluginCall call) {
        try {
            closeInputStream();

            File folder = new File(getContext().getCacheDir(), "VideoLab");
            if (!folder.exists() && !folder.mkdirs()) {
                call.reject("تعذر إنشاء مجلد الفيديو.");
                return;
            }

            String extension = call.getString("extension", ".mp4");
            if (!extension.matches("\\.[a-zA-Z0-9]{1,8}")) {
                extension = ".mp4";
            }

            inputFile = File.createTempFile("input_", extension, folder);
            inputStream = new FileOutputStream(inputFile, false);
            receivedBytes = 0;

            JSObject result = new JSObject();
            result.put("ready", true);
            call.resolve(result);

        } catch (Exception e) {
            call.reject("تعذر تجهيز الفيديو: " + e.getMessage());
        }
    }

    @PluginMethod
    public synchronized void appendChunk(PluginCall call) {
        try {
            if (inputStream == null) {
                call.reject("لم يتم تجهيز ملف الفيديو.");
                return;
            }

            String chunk = call.getString("data");
            if (chunk == null || chunk.isEmpty()) {
                call.reject("دفعة الفيديو فارغة.");
                return;
            }

            byte[] bytes = Base64.decode(chunk, Base64.DEFAULT);
            inputStream.write(bytes);
            receivedBytes += bytes.length;

            JSObject result = new JSObject();
            result.put("receivedBytes", receivedBytes);
            call.resolve(result);

        } catch (Exception e) {
            call.reject("تعذرت كتابة الفيديو: " + e.getMessage());
        }
    }

    @PluginMethod
    public synchronized void finishImport(PluginCall call) {
        try {
            closeInputStream();

            if (inputFile == null || !inputFile.exists() || receivedBytes == 0) {
                call.reject("ملف الفيديو غير مكتمل.");
                return;
            }

            JSObject result = new JSObject();
            result.put("path", inputFile.getAbsolutePath());
            result.put("size", receivedBytes);
            result.put("name", inputFile.getName());
            call.resolve(result);

        } catch (Exception e) {
            call.reject("تعذر إنهاء نقل الفيديو: " + e.getMessage());
        }
    }

    @PluginMethod
    public void checkEncoders(PluginCall call) {
        FFmpegKit.executeAsync("-hide_banner -encoders", session -> {
            if (!ReturnCode.isSuccess(session.getReturnCode())) {
                call.reject("فشل اختبار مشفرات FFmpeg.");
                return;
            }

            String output = session.getOutput();
            if (output == null) output = "";

            boolean x264 = output.contains("libx264");
            boolean x265 = output.contains("libx265");

            JSObject result = new JSObject();
            result.put("x264", x264);
            result.put("x265", x265);
            result.put("bothAvailable", x264 && x265);
            call.resolve(result);
        });
    }

    @PluginMethod
    public void startCompression(PluginCall call) {
        try {
            JSONObject data = call.getData();
            JSONObject settings = data.optJSONObject("settings");

            if (settings == null) {
                call.reject("إعدادات الضغط غير موجودة.");
                return;
            }

            String path = data.optString("path", "");
            File input = new File(path).getCanonicalFile();
            File folder = new File(getContext().getCacheDir(), "VideoLab")
                    .getCanonicalFile();

            if (!input.isFile() || !input.getParentFile().equals(folder)) {
                call.reject("ملف الفيديو غير صالح.");
                return;
            }

            if (activeSessionId != -1) {
                call.reject("هناك عملية ضغط تعمل بالفعل.");
                return;
            }

            String codec = settings.optString("codec", "libx264");
            if (!codec.equals("libx264") && !codec.equals("libx265")) {
                call.reject("الترميز المطلوب غير مدعوم.");
                return;
            }

            int crf = settings.optInt("crf", 23);
            if (crf < 0 || crf > 51) {
                call.reject("قيمة الجودة CRF غير صحيحة.");
                return;
            }

            String preset = settings.optString("preset", "medium");
            String[] presets = {
                "ultrafast", "superfast", "veryfast",
                "faster", "fast", "medium", "slow",
                "slower", "veryslow"
            };

            boolean validPreset = false;
            for (String p : presets) {
                if (p.equals(preset)) validPreset = true;
            }

            if (!validPreset) {
                call.reject("إعداد سرعة الترميز غير صحيح.");
                return;
            }

            boolean keepResolution = settings.optBoolean("keepResolution", true);
            boolean keepFps = settings.optBoolean("keepFps", true);
            boolean keepAudio = settings.optBoolean("keepAudio", true);

            StringBuilder command = new StringBuilder();
            command.append("-y -hide_banner -i \"")
                    .append(input.getAbsolutePath())
                    .append("\" -map 0:v:0 -map 0:a? ");

            command.append("-c:v ").append(codec);
            command.append(" -preset ").append(preset);
            command.append(" -crf ").append(crf);
            command.append(" -pix_fmt yuv420p ");

            if (!keepResolution) {
                int width = settings.optInt("width", 1280);
                int height = settings.optInt("height", 720);

                if (width < 2 || height < 2 ||
                    width > 7680 || height > 4320) {
                    call.reject("أبعاد الفيديو غير صحيحة.");
                    return;
                }

                width = width / 2 * 2;
                height = height / 2 * 2;

                command.append("-vf \"scale=")
                        .append(width).append(":").append(height)
                        .append(":force_original_aspect_ratio=decrease,")
                        .append("pad=").append(width).append(":").append(height)
                        .append(":(ow-iw)/2:(oh-ih)/2\" ");
            }

            if (!keepFps) {
                int fps = settings.optInt("fps", 30);
                if (fps < 1 || fps > 120) {
                    call.reject("معدل الإطارات غير صحيح.");
                    return;
                }
                command.append("-r ").append(fps).append(" ");
            }

            if (keepAudio) {
                command.append("-c:a aac -b:a 128k ");
            } else {
                command.append("-an ");
            }

            command.append("-movflags +faststart ");

            String name = settings.optString("outputName", "VideoLab_output");
            name = name.replaceAll("[^a-zA-Z0-9_\\-\\u0600-\\u06FF]", "_");
            if (name.isEmpty()) name = "VideoLab_output";
            if (!name.toLowerCase().endsWith(".mp4")) name += ".mp4";

            File output = new File(folder,
                    System.currentTimeMillis() + "_" + name);

            command.append("\"").append(output.getAbsolutePath()).append("\"");

            long durationMs = data.optLong("durationMs", 0);

            FFmpegSession session = FFmpegKit.executeAsync(
                command.toString(),

                completedSession -> {
                    activeSessionId = -1;

                    boolean success =
                        ReturnCode.isSuccess(completedSession.getReturnCode())
                        && output.exists()
                        && output.length() > 0;

                    File finalFile = output;
                    if (success) {
                        try {
                            File moviesDir = new File(
                                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                                "VideoLab"
                            );
                            if (!moviesDir.exists()) {
                                moviesDir.mkdirs();
                            }
                            final String safeOutputName = name;
                            File destFile = new File(moviesDir, safeOutputName);
                            Files.copy(output.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                            if (destFile.exists() && destFile.length() > 0) {
                                finalFile = destFile;
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    JSObject result = new JSObject();
                    result.put("success", success);
                    result.put("outputPath",
                        success ? finalFile.getAbsolutePath() : "");
                    result.put("outputSize",
                        success ? finalFile.length() : 0);
                    result.put("inputSize", input.length());

                    if (!success) {
                        result.put("message",
                            completedSession.getFailStackTrace() != null
                            ? completedSession.getFailStackTrace()
                            : "فشلت عملية الضغط.");
                    }

                    notifyListeners("compressionCompleted", result);
                },

                log -> { },

                statistics -> {
                    try {
                        double elapsed = statistics.getTime();
                        if (elapsed < 0) return;

                        int progress = 0;
                        if (durationMs > 0) {
                            progress = (int) Math.min(99, Math.max(0, (elapsed * 100.0) / durationMs));
                        }

                        long now = System.currentTimeMillis();
                        if (progress != lastNotifiedProgress && (now - lastProgressNotifyMs) >= 350) {
                            lastNotifiedProgress = progress;
                            lastProgressNotifyMs = now;

                            JSObject update = new JSObject();
                            update.put("progress", progress);
                            update.put("elapsedMs", elapsed);
                            notifyListeners("compressionProgress", update);
                        }
                    } catch (Exception ignored) {
                    }
                }
            );

            lastProgressNotifyMs = 0;
            lastNotifiedProgress = -1;
            activeSessionId = session.getSessionId();

            JSObject result = new JSObject();
            result.put("sessionId", activeSessionId);
            result.put("outputName", name);
            call.resolve(result);

        } catch (Exception e) {
            call.reject("تعذر بدء الضغط: " + e.getMessage());
        }
    }

    @PluginMethod
    public void cancelCompression(PluginCall call) {
        long id = activeSessionId;

        if (id == -1) {
            call.reject("لا توجد عملية ضغط نشطة.");
            return;
        }

        FFmpegKit.cancel(id);
        call.resolve();
    }

    private void closeInputStream() throws IOException {
        if (inputStream != null) {
            inputStream.flush();
            inputStream.close();
            inputStream = null;
        }
    }
}
