package com.kooo.evcam;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;

import androidx.core.content.ContextCompat;

import java.io.BufferedWriter;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 摄像头诊断工具。
 *
 * 目标：在无法连接 ADB 的车机上，一次性把“为什么摄像头打不开”所需的关键信息
 * 写进应用日志和独立报告文件，方便用户导出/截图/上传。
 *
 * 只读取系统公开的 Camera2 元数据，不修改相机状态；probeAll() 是显式的用户操作，
 * 会逐个短暂打开摄像头后立即关闭。
 */
public final class CameraDiagnostics {

    public static final String TAG = "CameraDiag";

    private CameraDiagnostics() {
    }

    public interface ProbeCallback {
        void onResult(String report);
    }

    // ==================== 报告生成 ====================

    public static String buildReport(Context context) {
        StringBuilder sb = new StringBuilder(16384);
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());

        sb.append("================ EVCam 摄像头诊断报告 ================\n");
        sb.append("生成时间: ").append(now).append("\n");
        sb.append("说明: 本报告只读取 Camera2 公开元数据；probe 结果会单独标注。\n\n");

        appendBuildInfo(sb);
        appendAppInfo(sb, context);
        appendConfigInfo(sb, context);
        appendPermissionInfo(sb, context);
        appendCameraServiceInfo(sb, context);
        appendCameraInventory(sb, context);
        appendVendorProbe(sb, context);
        appendRuntimeState(sb, context);
        appendEvsInfo(sb, context);

        sb.append("\n================ END ================\n");
        return sb.toString();
    }

    private static void appendBuildInfo(StringBuilder sb) {
        sb.append("---------- 设备信息 ----------\n");
        sb.append("MANUFACTURER = ").append(safe(Build.MANUFACTURER)).append("\n");
        sb.append("BRAND        = ").append(safe(Build.BRAND)).append("\n");
        sb.append("MODEL        = ").append(safe(Build.MODEL)).append("\n");
        sb.append("DEVICE       = ").append(safe(Build.DEVICE)).append("\n");
        sb.append("PRODUCT      = ").append(safe(Build.PRODUCT)).append("\n");
        sb.append("BOARD        = ").append(safe(Build.BOARD)).append("\n");
        sb.append("HARDWARE     = ").append(safe(Build.HARDWARE)).append("\n");
        sb.append("DISPLAY      = ").append(safe(Build.DISPLAY)).append("\n");
        sb.append("FINGERPRINT  = ").append(safe(Build.FINGERPRINT)).append("\n");
        sb.append("Android      = ").append(safe(Build.VERSION.RELEASE))
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABIS         = ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append("\n\n");
    }

    private static void appendAppInfo(StringBuilder sb, Context context) {
        sb.append("---------- 应用信息 ----------\n");
        sb.append("package = ").append(context.getPackageName()).append("\n");
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            sb.append("versionName = ").append(pi.versionName).append("\n");
            sb.append("versionCode = ").append(pi.getLongVersionCode()).append("\n");
        } catch (Exception e) {
            sb.append("version = unknown (").append(e.getClass().getSimpleName()).append(")\n");
        }
        sb.append("process = ").append(context.getApplicationInfo().processName).append("\n");
        sb.append("dataDir = ").append(context.getApplicationInfo().dataDir).append("\n\n");
    }

    private static void appendConfigInfo(StringBuilder sb, Context context) {
        sb.append("---------- 当前车型/录制配置 ----------\n");
        try {
            AppConfig cfg = new AppConfig(context);
            sb.append("carModel = ").append(cfg.getCarModel()).append("\n");
            sb.append("cameraCount = ").append(cfg.getCameraCount()).append("\n");
            sb.append("isCustomCarModel = ").append(cfg.isCustomCarModel()).append("\n");
            sb.append("configured front = ").append(cfg.getCameraId("front")).append("\n");
            sb.append("configured back  = ").append(cfg.getCameraId("back")).append("\n");
            sb.append("configured left  = ").append(cfg.getCameraId("left")).append("\n");
            sb.append("configured right = ").append(cfg.getCameraId("right")).append("\n");
            sb.append("recordingMode = ").append(cfg.getRecordingMode())
                    .append(" (useCodec=").append(cfg.shouldUseCodecRecording()).append(")\n");
            sb.append("targetResolution = ").append(cfg.getTargetResolution()).append("\n");
            sb.append("segmentMinutes = ").append(cfg.getSegmentDurationMinutes()).append("\n");
            sb.append("storageLocation = ").append(cfg.getStorageLocation()).append("\n");
            sb.append("floatingWindow = ").append(cfg.isFloatingWindowEnabled()).append("\n");
        } catch (Exception e) {
            sb.append("读取 AppConfig 失败: ").append(e).append("\n");
        }
        sb.append("\n");
    }

    private static void appendPermissionInfo(StringBuilder sb, Context context) {
        sb.append("---------- 权限状态 ----------\n");
        appendPermission(sb, context, Manifest.permission.CAMERA);
        appendPermission(sb, context, Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT <= 32) {
            appendPermission(sb, context, Manifest.permission.WRITE_EXTERNAL_STORAGE);
            appendPermission(sb, context, Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        appendPermission(sb, context, Manifest.permission.READ_MEDIA_VIDEO);
        appendPermission(sb, context, Manifest.permission.READ_MEDIA_IMAGES);
        appendPermission(sb, context, Manifest.permission.POST_NOTIFICATIONS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            boolean manager;
            try {
                manager = Environment.isExternalStorageManager();
            } catch (Exception e) {
                manager = false;
            }
            sb.append("MANAGE_EXTERNAL_STORAGE = ").append(manager ? "GRANTED" : "DENIED").append("\n");
        } else {
            sb.append("MANAGE_EXTERNAL_STORAGE = N/A (API < 30)\n");
        }
        try {
            sb.append("SYSTEM_ALERT_WINDOW = ")
                    .append(Settings.canDrawOverlays(context) ? "GRANTED" : "DENIED").append("\n");
        } catch (Exception e) {
            sb.append("SYSTEM_ALERT_WINDOW = unknown (").append(e.getClass().getSimpleName()).append(")\n");
        }
        sb.append("\n");
    }

    private static void appendPermission(StringBuilder sb, Context context, String permission) {
        try {
            int result = ContextCompat.checkSelfPermission(context, permission);
            sb.append(permission).append(" = ")
                    .append(result == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED")
                    .append("\n");
        } catch (Exception e) {
            sb.append(permission).append(" = unknown (").append(e.getClass().getSimpleName()).append(")\n");
        }
    }

    private static void appendCameraServiceInfo(StringBuilder sb, Context context) {
        sb.append("---------- CameraService ----------\n");
        CameraManager cm = getCameraManager(context);
        if (cm == null) {
            sb.append("CameraManager = NULL\n\n");
            return;
        }
        try {
            String[] ids = cm.getCameraIdList();
            sb.append("cameraIdList.length = ").append(ids.length).append("\n");
            sb.append("cameraIdList = ").append(Arrays.toString(ids)).append("\n");
        } catch (CameraAccessException e) {
            sb.append("getCameraIdList FAILED: CameraAccessException reason=")
                    .append(e.getReason()).append(" (").append(cameraAccessReasonName(e.getReason())).append(")")
                    .append(", message=").append(e.getMessage()).append("\n");
        } catch (Exception e) {
            sb.append("getCameraIdList FAILED: ").append(e).append("\n");
        }
        sb.append("\n");
    }

    private static void appendCameraInventory(StringBuilder sb, Context context) {
        sb.append("---------- 摄像头能力清单 ----------\n");
        CameraManager cm = getCameraManager(context);
        if (cm == null) {
            sb.append("CameraManager = NULL\n\n");
            return;
        }

        String[] ids;
        try {
            ids = cm.getCameraIdList();
        } catch (Exception e) {
            sb.append("无法读取摄像头列表: ").append(e).append("\n\n");
            return;
        }

        if (ids.length == 0) {
            sb.append("设备未向普通应用暴露任何 Camera2 摄像头。\n");
            sb.append("可能原因：车机把环视摄像头放在 EVS/VHAL/私有 HAL，只有系统签名应用可访问。\n\n");
            return;
        }

        for (String id : ids) {
            sb.append("[Camera ").append(id).append("]\n");
            try {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                appendCharacteristic(sb, c);
            } catch (Exception e) {
                sb.append("  getCameraCharacteristics FAILED: ").append(e).append("\n");
            }
            sb.append("\n");
        }
    }

    private static void appendCharacteristic(StringBuilder sb, CameraCharacteristics c) {
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        sb.append("  facing = ").append(facingName(facing)).append("\n");

        Integer level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        sb.append("  hardwareLevel = ").append(hardwareLevelName(level)).append("\n");

        Integer orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sb.append("  sensorOrientation = ").append(orientation == null ? "null" : orientation).append("\n");

        try {
            Object active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            sb.append("  activeArray = ").append(active).append("\n");
        } catch (Exception ignored) {
        }
        try {
            Size pixel = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            sb.append("  pixelArray = ").append(pixel).append("\n");
        } catch (Exception ignored) {
        }
        try {
            SizeF physical = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            sb.append("  physicalSize = ").append(physical).append("\n");
        } catch (Exception ignored) {
        }
        try {
            float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            sb.append("  focalLengths = ").append(focal == null ? "null" : Arrays.toString(focal)).append("\n");
        } catch (Exception ignored) {
        }
        try {
            float[] aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            sb.append("  apertures = ").append(aperture == null ? "null" : Arrays.toString(aperture)).append("\n");
        } catch (Exception ignored) {
        }
        try {
            Set<String> physicalIds = c.getPhysicalCameraIds();
            sb.append("  physicalCameraIds = ").append(physicalIds).append("\n");
        } catch (Exception ignored) {
        }
        try {
            int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            sb.append("  capabilities = ").append(capabilitiesName(caps)).append("\n");
        } catch (Exception ignored) {
        }
        try {
            Range<Integer>[] fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            sb.append("  aeFpsRanges = ").append(fps == null ? "null" : Arrays.toString(fps)).append("\n");
        } catch (Exception ignored) {
        }
        try {
            int max = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) == null
                    ? -1 : c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES).length;
            sb.append("  aeAvailableModeCount = ").append(max).append("\n");
        } catch (Exception ignored) {
        }

        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) {
            sb.append("  StreamConfigurationMap = NULL\n");
            return;
        }

        appendSizes(sb, "PRIVATE", safeSizes(map, ImageFormat.PRIVATE));
        appendSizes(sb, "YUV_420_888", safeSizes(map, ImageFormat.YUV_420_888));
        appendSizes(sb, "JPEG", safeSizes(map, ImageFormat.JPEG));
        appendSizes(sb, "SurfaceTexture", safeSizes(map, android.graphics.SurfaceTexture.class));
    }

    private static Size[] safeSizes(StreamConfigurationMap map, int format) {
        try {
            return map.getOutputSizes(format);
        } catch (Exception e) {
            return null;
        }
    }

    private static Size[] safeSizes(StreamConfigurationMap map, Class<?> klass) {
        try {
            return map.getOutputSizes(klass);
        } catch (Exception e) {
            return null;
        }
    }

    private static void appendSizes(StringBuilder sb, String label, Size[] sizes) {
        if (sizes == null) {
            sb.append("  ").append(label).append(" = null\n");
            return;
        }
        sb.append("  ").append(label).append(" (").append(sizes.length).append("): ");
        int limit = Math.min(sizes.length, 16);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(", ");
            sb.append(sizes[i].getWidth()).append("x").append(sizes[i].getHeight());
        }
        if (sizes.length > limit) {
            sb.append(", ... +").append(sizes.length - limit);
        }
        sb.append("\n");
    }

    private static void appendVendorProbe(StringBuilder sb, Context context) {
        sb.append("---------- 厂商/系统 Camera 接口探测 ----------\n");
        sb.append("目的：确认车机是否把 360 摄像头放在私有服务/EVS/AVM，而不是 Camera2。\n");

        appendServiceManagerInfo(sb);
        appendEcarxCarManagers(sb, context);
        appendVendorClassCandidates(sb);
        appendDevNodes(sb);
        appendGetprop(sb);
        appendDumpsysCamera(sb);

        sb.append("\n");
    }

    private static void appendServiceManagerInfo(StringBuilder sb) {
        sb.append("\n[ServiceManager]\n");
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method list = sm.getMethod("listServices");
            String[] services = (String[]) list.invoke(null);
            if (services == null) {
                sb.append("listServices = null\n");
            } else {
                sb.append("service count = ").append(services.length).append("\n");
                for (String s : services) {
                    String low = s.toLowerCase(Locale.US);
                    if (low.contains("camera") || low.contains("evs") || low.contains("avm")
                            || low.contains("video") || low.contains("vision") || low.contains("surround")
                            || low.contains("panorama") || low.contains("ecarx") || low.contains("dvr")
                            || low.contains("image") || low.contains("display")) {
                        sb.append("  service: ").append(s).append("\n");
                    }
                }
            }

            Method getService = sm.getMethod("getService", String.class);
            String[] candidates = {
                    "media.camera", "camera", "camera_service", "evs", "evs_service",
                    "avm", "avm_service", "ecarx_avm", "ecarx_camera", "ecarxcar_service",
                    "car_service", "auto_camera", "surround_view", "panorama", "dvr"
            };
            for (String name : candidates) {
                try {
                    Object binder = getService.invoke(null, name);
                    if (binder != null) {
                        sb.append("  getService(").append(name).append(") = ")
                                .append(binder.getClass().getName()).append("\n");
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            sb.append("ServiceManager probe failed: ").append(t).append("\n");
        }
    }

    private static void appendEcarxCarManagers(StringBuilder sb, Context context) {
        sb.append("\n[ECARX Car Managers]\n");
        Object eCarXCar = null;
        Object car = null;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object binder = sm.getMethod("getService", String.class).invoke(null, "ecarxcar_service");
            sb.append("ecarxcar_service binder = ").append(binder != null).append("\n");
            if (binder == null) {
                return;
            }

            Class<?> stub = Class.forName("ecarx.car.IECarXCar$Stub");
            eCarXCar = stub.getMethod("asInterface", Class.forName("android.os.IBinder"))
                    .invoke(null, binder);
            sb.append("IECarXCar = ").append(eCarXCar == null ? "null" : eCarXCar.getClass().getName()).append("\n");

            Class<?> carClass = Class.forName("ecarx.car.ECarXCar");
            Class<?> iClass = Class.forName("ecarx.car.IECarXCar");
            car = carClass.getMethod("createCar", Context.class, iClass).invoke(null, context, eCarXCar);
            sb.append("ECarXCar = ").append(car == null ? "null" : car.getClass().getName()).append("\n");
            if (car == null) {
                return;
            }

            Method getManager = car.getClass().getMethod("getCarManager", String.class, iClass);
            String[] candidates = {
                    "car_camera", "car_camera_manager", "car_avm", "car_surround",
                    "car_surround_view", "car_evs", "car_video", "car_vision",
                    "car_dvr", "car_recorder", "car_panorama", "camera", "avm",
                    "surround_view", "car_adas", "car_sensor"
            };
            for (String name : candidates) {
                try {
                    Object manager = getManager.invoke(car, name, eCarXCar);
                    sb.append("  manager[").append(name).append("] = ")
                            .append(manager == null ? "null" : manager.getClass().getName()).append("\n");
                    if (manager != null) {
                        appendPublicMethods(sb, manager.getClass(), "    ");
                    }
                } catch (Throwable t) {
                    sb.append("  manager[").append(name).append("] failed: ")
                            .append(t.getClass().getSimpleName()).append(": ")
                            .append(t.getMessage()).append("\n");
                }
            }
        } catch (Throwable t) {
            sb.append("ECARX Car probe failed: ").append(t).append("\n");
        }
    }

    private static void appendVendorClassCandidates(StringBuilder sb) {
        sb.append("\n[厂商 Camera 类候选]\n");
        String[] classes = {
                "com.ecarx.xui.adaptapi.car.camera.CarCamera",
                "com.ecarx.xui.adaptapi.car.camera.CarCameraManager",
                "com.ecarx.xui.adaptapi.car.camera.CarCameraService",
                "com.ecarx.xui.adaptapi.car.avm.CarAVM",
                "com.ecarx.xui.adaptapi.car.avm.CarAvmManager",
                "com.ecarx.xui.adaptapi.car.surround.CarSurroundView",
                "ecarx.car.camera.ECarXCameraManager",
                "ecarx.car.camera.IECarXCamera",
                "ecarx.car.ECarXCameraManager",
                "android.hardware.automotive.evs.EvsEnumerator",
                "android.hardware.automotive.evs.EvsCamera",
                "vendor.ecarx.camera.EcarxCameraManager"
        };
        for (String name : classes) {
            try {
                Class<?> c = Class.forName(name);
                sb.append("  ").append(name).append(" = FOUND\n");
                appendPublicMethods(sb, c, "    ");
            } catch (Throwable t) {
                sb.append("  ").append(name).append(" = not found\n");
            }
        }
    }

    private static void appendPublicMethods(StringBuilder sb, Class<?> clazz, String indent) {
        try {
            Method[] methods = clazz.getMethods();
            int count = 0;
            for (Method m : methods) {
                if (m.getDeclaringClass() == Object.class) {
                    continue;
                }
                sb.append(indent).append(m.getName()).append("(");
                Class<?>[] params = m.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(params[i].getSimpleName());
                }
                sb.append(") -> ").append(m.getReturnType().getSimpleName()).append("\n");
                if (++count >= 80) {
                    sb.append(indent).append("... (methods truncated)\n");
                    break;
                }
            }
        } catch (Throwable t) {
            sb.append(indent).append("getMethods failed: ").append(t).append("\n");
        }
    }

    private static void appendDevNodes(StringBuilder sb) {
        sb.append("\n[/dev 设备节点]\n");
        try {
            File dev = new File("/dev");
            String[] names = dev.list();
            if (names == null) {
                sb.append("/dev list = null (SELinux/权限限制)\n");
            } else {
                sb.append("/dev entries = ").append(names.length).append("\n");
                int matched = 0;
                for (String name : names) {
                    String low = name.toLowerCase(Locale.US);
                    if (low.contains("video") || low.contains("evs") || low.contains("v4l")
                            || low.contains("cam") || low.contains("media")) {
                        File f = new File(dev, name);
                        sb.append("  /dev/").append(name)
                                .append(" exists=").append(f.exists())
                                .append(", canRead=").append(f.canRead())
                                .append(", canWrite=").append(f.canWrite()).append("\n");
                        matched++;
                        if (matched >= 60) {
                            sb.append("  ... (truncated)\n");
                            break;
                        }
                    }
                }
                if (matched == 0) {
                    sb.append("  no video/evs/v4l/cam/media nodes visible\n");
                }
            }
        } catch (Throwable t) {
            sb.append("/dev probe failed: ").append(t).append("\n");
        }
    }

    private static void appendGetprop(StringBuilder sb) {
        sb.append("\n[getprop 相关属性]\n");
        String output = execCommand(new String[]{"getprop"}, 2000, 800);
        if (output.startsWith("exec failed")) {
            sb.append(output);
            return;
        }
        String[] lines = output.split("\n");
        int matched = 0;
        for (String line : lines) {
            String low = line.toLowerCase(Locale.US);
            if (low.contains("camera") || low.contains("evs") || low.contains("avm")
                    || low.contains("video") || low.contains("vision") || low.contains("surround")
                    || low.contains("ecarx") || low.contains("dvr") || low.contains("panorama")
                    || low.contains("vx11") || low.contains("se1000")) {
                sb.append("  ").append(line).append("\n");
                matched++;
                if (matched >= 80) {
                    sb.append("  ... (truncated)\n");
                    break;
                }
            }
        }
        if (matched == 0) {
            sb.append("  no matching properties\n");
        }
    }

    private static void appendDumpsysCamera(StringBuilder sb) {
        sb.append("\n[dumpsys media.camera]\n");
        String output = execCommand(new String[]{"dumpsys", "media.camera"}, 3000, 120);
        if (output.isEmpty()) {
            sb.append("  (empty output)\n");
        } else {
            sb.append(output);
            if (!output.endsWith("\n")) sb.append("\n");
        }
    }

    private static String execCommand(String[] command, long timeoutMs, int maxLines) {
        Process process = null;
        StringBuilder output = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            process = pb.start();
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            int count = 0;
            while ((line = reader.readLine()) != null && count < maxLines) {
                output.append(line).append('\n');
                count++;
            }
            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroy();
            }
            return output.toString();
        } catch (Throwable t) {
            return "exec failed: " + t + "\n";
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void appendRuntimeState(StringBuilder sb, Context context) {
        sb.append("---------- 当前 CameraManager 运行状态 ----------\n");
        try {
            com.kooo.evcam.camera.MultiCameraManager manager =
                    com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
            if (manager == null) {
                sb.append("MultiCameraManager = NULL (尚未初始化)\n");
            } else {
                sb.append("connectedCameras = ").append(manager.getConnectedCameraCount()).append("\n");
                sb.append("isRecording = ").append(manager.isRecording()).append("\n");
                String summary = manager.getDiagnosticSummary();
                sb.append(summary == null ? "" : summary).append("\n");
            }
        } catch (Exception e) {
            sb.append("读取运行状态失败: ").append(e).append("\n");
        }
        sb.append("\n");
    }

    // ==================== 日志输出 / 导出 ====================

    public static void logEnvironment(Context context) {
        appendToAppLog("---------- 设备信息 ----------");
        appendToAppLog("MANUFACTURER=" + safe(Build.MANUFACTURER)
                + ", BRAND=" + safe(Build.BRAND)
                + ", MODEL=" + safe(Build.MODEL)
                + ", DEVICE=" + safe(Build.DEVICE)
                + ", PRODUCT=" + safe(Build.PRODUCT)
                + ", BOARD=" + safe(Build.BOARD)
                + ", HARDWARE=" + safe(Build.HARDWARE));
        appendToAppLog("Android=" + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + ", abis=" + Arrays.toString(Build.SUPPORTED_ABIS));
        appendToAppLog("package=" + context.getPackageName() + ", version=" + versionName(context));
        try {
            AppConfig cfg = new AppConfig(context);
            appendToAppLog("carModel=" + cfg.getCarModel()
                    + ", cameraCount=" + cfg.getCameraCount()
                    + ", custom=" + cfg.isCustomCarModel()
                    + ", recordingMode=" + cfg.getRecordingMode()
                    + ", useCodec=" + cfg.shouldUseCodecRecording()
                    + ", targetResolution=" + cfg.getTargetResolution());
            appendToAppLog("configured IDs: front=" + cfg.getCameraId("front")
                    + ", back=" + cfg.getCameraId("back")
                    + ", left=" + cfg.getCameraId("left")
                    + ", right=" + cfg.getCameraId("right"));
        } catch (Exception e) {
            appendToAppLog("读取车型配置失败: " + e);
        }

        appendPermissionInfoToLog(context);
    }

    public static void logCameraInventory(Context context) {
        CameraManager cm = getCameraManager(context);
        if (cm == null) {
            appendToAppLog("CameraManager = NULL");
            return;
        }

        String[] ids;
        try {
            ids = cm.getCameraIdList();
        } catch (Exception e) {
            appendToAppLog("getCameraIdList FAILED: " + e);
            return;
        }

        appendToAppLog("Camera2 暴露的摄像头数量=" + ids.length + ", IDs=" + Arrays.toString(ids));
        if (ids.length == 0) {
            appendToAppLog("警告: 普通应用看不到任何 Camera2 摄像头，环视可能走 EVS/VHAL 私有 HAL");
            return;
        }

        for (String id : ids) {
            try {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                Integer level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
                Integer orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                Size[] privateSizes = map == null ? null : safeSizes(map, ImageFormat.PRIVATE);
                Size[] textureSizes = map == null ? null : safeSizes(map, android.graphics.SurfaceTexture.class);
                String topPrivate = topSizes(privateSizes, 6);
                String topTexture = topSizes(textureSizes, 6);
                appendToAppLog("Camera " + id
                        + ": facing=" + facingName(facing)
                        + ", level=" + hardwareLevelName(level)
                        + ", sensorOrientation=" + orientation
                        + ", physicalIds=" + safePhysicalIds(c)
                        + ", PRIVATE=" + topPrivate
                        + ", SurfaceTexture=" + topTexture);
            } catch (Exception e) {
                appendToAppLog("Camera " + id + " characteristics FAILED: " + e);
            }
        }
    }

    /**
     * EVS / daemon 诊断：装的是平台版还是普通版、su 是否可用、
     * daemon 是否在跑、AVM 检测状态、daemon 日志尾部。
     */
    private static void appendEvsInfo(StringBuilder sb, Context context) {
        sb.append("---------- EVS / daemon 状态 ----------\n");
        int uid = android.os.Process.myUid();
        sb.append("uid = ").append(uid)
                .append(uid == 2000 ? " (platform/shell)" : " (standard app)")
                .append("\n");
        try {
            AppConfig cfg = new AppConfig(context);
            sb.append("evsModeEnabled = ").append(cfg.isEvsModeEnabled()).append("\n");
            sb.append("evsAutoRecordOnBoot = ").append(cfg.isEvsAutoRecordOnBoot()).append("\n");
        } catch (Throwable t) {
            sb.append("appConfig error = ").append(t).append("\n");
        }
        sb.append("evsServiceRunning = ").append(EvsRecordingService.isRunning()).append("\n");
        sb.append("evsAvmPaused = ").append(EvsRecordingService.isAvmPaused()).append("\n");
        try {
            sb.append("socketAvailable = ")
                    .append(EvsCaptureStarter.isSocketAvailable()).append("\n");
        } catch (Throwable t) {
            sb.append("socketAvailable error = ").append(t).append("\n");
        }
        sb.append("directSu(appProcess) = ").append(EvsCaptureStarter.diagnoseSu())
                .append("  (zygote 进程通常为 false，属正常；hook 走本地 ADB)\n");
        // 本机 root 通道：app 自己的 adbkey + 127.0.0.1:5555 + su 0。
        // 这一行才是 hook/原厂控制实际使用的通道，directSu=false 不代表没有 root。
        String rootBridge = EvsCaptureStarter.runRootCommandAdb(context, "id -u").trim();
        sb.append("rootBridge(localAdb) = ")
                .append("0".equals(rootBridge) ? "ok uid=0 (app adbkey authorized)"
                        : rootBridge)
                .append("\n");
        sb.append("forceUsed = ").append(EvsCaptureStarter.wasForceUsed()).append("\n");
        sb.append("lastStatus = ").append(EvsCaptureStarter.getLastStatus()).append("\n");
        sb.append("daemonPid = ").append(EvsCaptureStarter.findDaemonPid()).append("\n");
        try {
            sb.append("avmDetect = ").append(AvmForegroundMonitor.describe(context)).append("\n");
        } catch (Throwable t) {
            sb.append("avmDetect error = ").append(t).append("\n");
        }
        sb.append("ro.boot.selinux = ").append(getSystemProp("ro.boot.selinux")).append("\n");
        sb.append("VIDEO_REQUEST_AVM = ").append(getSystemProp("VIDEO_REQUEST_AVM")).append("\n");
        sb.append("VIDEO_REQUEST_AVM_PROCESS = ")
                .append(getSystemProp("VIDEO_REQUEST_AVM_PROCESS")).append("\n");
        sb.append("evs_app.camera_status = ")
                .append(getSystemProp("evs_app.camera_status")).append("\n");
        sb.append("evs_app.camera_check = ")
                .append(getSystemProp("evs_app.camera_check")).append("\n");
        sb.append("\n---------- lshal EVS ----------\n");
        sb.append(EvsCaptureStarter.runRootCommandAdb(context,
                "lshal 2>/dev/null | grep -i evs")).append("\n");
        sb.append("\n---------- ps EVS ----------\n");
        sb.append(EvsCaptureStarter.runRootCommandAdb(context,
                "ps -A 2>/dev/null | grep -iE 'evs|avm'")).append("\n");
        sb.append("\n---------- evs_camera_daemon.log (tail) ----------\n");
        sb.append(EvsCaptureStarter.readDaemonLog(context)).append("\n\n");
    }

    private static String getSystemProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get =
                    sp.getMethod("get", String.class, String.class);
            Object value = get.invoke(null, key, "");
            return value == null ? "" : value.toString();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static void appendPermissionInfoToLog(Context context) {
        appendToAppLog("CAMERA=" + permissionState(context, Manifest.permission.CAMERA)
                + ", RECORD_AUDIO=" + permissionState(context, Manifest.permission.RECORD_AUDIO)
                + ", READ_MEDIA_VIDEO=" + permissionState(context, Manifest.permission.READ_MEDIA_VIDEO)
                + ", READ_MEDIA_IMAGES=" + permissionState(context, Manifest.permission.READ_MEDIA_IMAGES)
                + ", POST_NOTIFICATIONS=" + permissionState(context, Manifest.permission.POST_NOTIFICATIONS));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            boolean manager;
            try {
                manager = Environment.isExternalStorageManager();
            } catch (Exception e) {
                manager = false;
            }
            appendToAppLog("MANAGE_EXTERNAL_STORAGE=" + (manager ? "GRANTED" : "DENIED"));
        }
        try {
            appendToAppLog("SYSTEM_ALERT_WINDOW=" + (Settings.canDrawOverlays(context) ? "GRANTED" : "DENIED"));
        } catch (Exception ignored) {
        }
    }

    public static void logFullReport(Context context) {
        logReportText(buildReport(context));
    }

    public static void logReportText(String report) {
        if (report == null) return;
        for (String line : report.split("\n", -1)) {
            appendToAppLog(line);
        }
    }

    public static File saveReport(Context context, String report) {
        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String fileName = "camera_diag_" + timestamp + ".txt";

        File primaryDir = context.getExternalFilesDir("diagnostics");
        if (primaryDir == null) {
            primaryDir = new File(context.getFilesDir(), "diagnostics");
        }
        primaryDir.mkdirs();
        File primary = new File(primaryDir, fileName);
        if (writeFile(primary, report)) {
            appendToAppLog("诊断报告已保存: " + primary.getAbsolutePath());
        }

        // 额外尝试写一份到公共 Download/EVCam_Log，方便用户用文件管理器/U 盘取走。
        try {
            File publicDir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "EVCam_Log");
            publicDir.mkdirs();
            File publicFile = new File(publicDir, fileName);
            if (writeFile(publicFile, report)) {
                appendToAppLog("诊断报告副本: " + publicFile.getAbsolutePath());
            }
        } catch (Exception e) {
            appendToAppLog("写公共下载目录失败（不影响主报告）: " + e.getMessage());
        }

        return primary;
    }

    private static boolean writeFile(File file, String content) {
        try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                new FileOutputStream(file), StandardCharsets.UTF_8))) {
            writer.write(content);
            return true;
        } catch (Exception e) {
            AppLog.w(TAG, "writeFile failed: " + file + ", " + e.getMessage());
            return false;
        }
    }

    // ==================== 逐个探测（用户显式触发） ====================

    /**
     * 逐个打开摄像头 ID，确认哪些 ID 真正可被当前应用打开。
     * 会短暂占用摄像头，调用前应先关闭预览/录制。
     */
    public static void probeAll(Context context, ProbeCallback callback) {
        final Context appContext = context.getApplicationContext();
        new Thread(() -> {
            StringBuilder sb = new StringBuilder(4096);
            sb.append("\n---------- 逐个摄像头打开探测 ----------\n");
            sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date())).append("\n");
            sb.append("说明: 每个 ID 最多等待 3 秒，打开成功后立即关闭。\n");

            CameraManager cm = getCameraManager(appContext);
            if (cm == null) {
                sb.append("CameraManager = NULL\n");
                finishProbe(callback, sb);
                return;
            }

            String[] ids;
            try {
                ids = cm.getCameraIdList();
            } catch (Exception e) {
                sb.append("getCameraIdList FAILED: ").append(e).append("\n");
                finishProbe(callback, sb);
                return;
            }

            if (ids.length == 0) {
                sb.append("没有可探测的 Camera2 ID。\n");
                finishProbe(callback, sb);
                return;
            }

            HandlerThread thread = new HandlerThread("CameraProbe");
            thread.start();
            Handler handler = new Handler(thread.getLooper());

            for (String id : ids) {
                long start = System.currentTimeMillis();
                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicReference<String> result = new AtomicReference<>("UNKNOWN");
                final AtomicReference<CameraDevice> deviceRef = new AtomicReference<>();
                final AtomicBoolean timedOut = new AtomicBoolean(false);

                CameraDevice.StateCallback cb = new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        if (timedOut.get()) {
                            try {
                                camera.close();
                            } catch (Exception ignored) {
                            }
                            result.set("OPENED_AFTER_TIMEOUT");
                            latch.countDown();
                            return;
                        }
                        deviceRef.set(camera);
                        result.set("OPENED");
                        latch.countDown();
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        camera.close();
                        result.set("DISCONNECTED");
                        latch.countDown();
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        camera.close();
                        result.set("ERROR " + error + " (" + deviceErrorName(error) + ")");
                        latch.countDown();
                    }
                };

                try {
                    cm.openCamera(id, cb, handler);
                    boolean done = latch.await(3, TimeUnit.SECONDS);
                    if (!done) {
                        timedOut.set(true);
                        result.set("TIMEOUT(3s)");
                    }
                    CameraDevice device = deviceRef.getAndSet(null);
                    if (device != null) {
                        try {
                            device.close();
                        } catch (Exception ignored) {
                        }
                    }
                } catch (CameraAccessException e) {
                    result.set("CameraAccessException reason=" + e.getReason()
                            + " (" + cameraAccessReasonName(e.getReason()) + ")");
                } catch (SecurityException e) {
                    result.set("SecurityException: " + e.getMessage());
                } catch (Exception e) {
                    result.set(e.getClass().getSimpleName() + ": " + e.getMessage());
                }

                long cost = System.currentTimeMillis() - start;
                String line = "Camera " + id + " -> " + result.get() + " (" + cost + "ms)";
                sb.append(line).append("\n");
                appendToAppLog("PROBE " + line);

                try {
                    Thread.sleep(300);
                } catch (InterruptedException ignored) {
                }
            }

            try {
                thread.quitSafely();
            } catch (Exception ignored) {
            }
            finishProbe(callback, sb);
        }, "CameraProbeCoordinator").start();
    }

    private static void finishProbe(ProbeCallback callback, StringBuilder sb) {
        sb.append("---------- 探测结束 ----------\n");
        String report = sb.toString();
        for (String line : report.split("\n", -1)) {
            appendToAppLog(line);
        }
        if (callback != null) {
            callback.onResult(report);
        }
    }

    // ==================== 错误码映射 ====================

    public static String deviceErrorName(int error) {
        switch (error) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
                return "ERROR_CAMERA_IN_USE: 摄像头被其他应用/服务占用";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                return "ERROR_MAX_CAMERAS_IN_USE: 超过系统允许同时打开的摄像头数";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
                return "ERROR_CAMERA_DISABLED: 摄像头被系统策略禁用";
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
                return "ERROR_CAMERA_DEVICE: 设备/HAL 错误";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                return "ERROR_CAMERA_SERVICE: CameraService 错误";
            default:
                return "UNKNOWN(" + error + ")";
        }
    }

    public static String cameraAccessReasonName(int reason) {
        switch (reason) {
            case CameraAccessException.CAMERA_DISABLED:
                return "CAMERA_DISABLED";
            case CameraAccessException.CAMERA_DISCONNECTED:
                return "CAMERA_DISCONNECTED";
            case CameraAccessException.CAMERA_ERROR:
                return "CAMERA_ERROR";
            case CameraAccessException.CAMERA_IN_USE:
                return "CAMERA_IN_USE";
            case CameraAccessException.MAX_CAMERAS_IN_USE:
                return "MAX_CAMERAS_IN_USE";
            default:
                return "UNKNOWN(" + reason + ")";
        }
    }

    public static String facingName(Integer facing) {
        if (facing == null) return "null";
        switch (facing) {
            case CameraCharacteristics.LENS_FACING_FRONT:
                return "FRONT";
            case CameraCharacteristics.LENS_FACING_BACK:
                return "BACK";
            case CameraCharacteristics.LENS_FACING_EXTERNAL:
                return "EXTERNAL";
            default:
                return "UNKNOWN(" + facing + ")";
        }
    }

    public static String hardwareLevelName(Integer level) {
        if (level == null) return "null";
        switch (level) {
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY:
                return "LEGACY";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED:
                return "LIMITED";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL:
                return "FULL";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3:
                return "LEVEL_3";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL:
                return "EXTERNAL";
            default:
                return "UNKNOWN(" + level + ")";
        }
    }

    private static String capabilitiesName(int[] caps) {
        if (caps == null) return "null";
        List<String> names = new ArrayList<>();
        for (int cap : caps) {
            switch (cap) {
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE:
                    names.add("BACKWARD_COMPATIBLE");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR:
                    names.add("MANUAL_SENSOR");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING:
                    names.add("MANUAL_POST_PROCESSING");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW:
                    names.add("RAW");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS:
                    names.add("READ_SENSOR_SETTINGS");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE:
                    names.add("BURST_CAPTURE");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT:
                    names.add("DEPTH_OUTPUT");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA:
                    names.add("LOGICAL_MULTI_CAMERA");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME:
                    names.add("MONOCHROME");
                    break;
                case CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA:
                    names.add("SECURE_IMAGE_DATA");
                    break;
                default:
                    names.add(String.valueOf(cap));
            }
        }
        return names.toString();
    }

    // ==================== 小工具 ====================

    private static CameraManager getCameraManager(Context context) {
        try {
            return (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        } catch (Exception e) {
            return null;
        }
    }

    private static String permissionState(Context context, String permission) {
        try {
            return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
                    ? "GRANTED" : "DENIED";
        } catch (Exception e) {
            return "UNKNOWN";
        }
    }

    private static String versionName(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static String safe(String value) {
        return value == null ? "null" : value;
    }

    private static String safePhysicalIds(CameraCharacteristics c) {
        try {
            return c.getPhysicalCameraIds().toString();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static String topSizes(Size[] sizes, int limit) {
        if (sizes == null) return "null";
        StringBuilder sb = new StringBuilder();
        int count = Math.min(sizes.length, limit);
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(",");
            sb.append(sizes[i].getWidth()).append("x").append(sizes[i].getHeight());
        }
        if (sizes.length > count) {
            sb.append(",...+").append(sizes.length - count);
        }
        return sb.toString();
    }

    private static void appendToAppLog(String line) {
        // 保持日志级别为 INFO，确保即使 Debug 开关未开也能在“保存日志/一键上传”里看到。
        AppLog.i(TAG, line);
    }
}
