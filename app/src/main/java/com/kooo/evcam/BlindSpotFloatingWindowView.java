package com.kooo.evcam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Size;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.content.Intent;
import android.graphics.Color;

import com.kooo.evcam.camera.CameraManagerHolder;
import com.kooo.evcam.camera.MultiCameraManager;
import com.kooo.evcam.camera.SingleCamera;

/**
 * 独立补盲悬浮窗视图
 * 支持拖动和边缘缩放
 */
public class BlindSpotFloatingWindowView extends FrameLayout {
    private static final String TAG = "BlindSpotFloatingWindowView";
    private static final int RESIZE_THRESHOLD = 50;

    private WindowManager windowManager;
    public WindowManager.LayoutParams params; // 改为public以便Service访问
    private AppConfig appConfig;
    private TextureView textureView;
    private Surface cachedSurface;
    private SingleCamera currentCamera;
    private String cameraPos = "right"; // 默认用右摄像头测试
    private boolean isSetupMode = false;
    private int currentRotation = 0;
    private boolean isAdjustPreviewMode = false;
    private boolean isSupervisionMode = false; // 超视模式标志
    private boolean isSupervisionAdjustMode = false; // 超视模式调整状态
    private BlindSpotFloatingWindowView supervisionPartner; // 超视模式配对窗口
    private View supervisionAdjustPanel; // 超视模式调整面板
    
    // 长按和拖拽相关
    private static final long LONG_PRESS_DURATION = 500; // 长按时间阈值
    private static final int TOUCH_SLOP = 20; // 触摸移动阈值
    private boolean isLongPress = false;
    private boolean isDragging = false;
    private float touchStartX, touchStartY;
    private long touchStartTime;
    private Handler longPressHandler = new Handler(Looper.getMainLooper());
    private Runnable longPressRunnable;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int retryBindCount = 0;
    private Runnable retryBindRunnable;
    private android.animation.ValueAnimator windowAnimator;
    private boolean pendingShowAnimation = false;
    private Runnable showAnimFallback;

    private float lastX, lastY;
    private float initialX, initialY;
    private int initialWidth, initialHeight;
    private boolean isResizing = false;
    private int resizeMode = 0;
    private boolean isCurrentlySwapped = false;
    private boolean hasUnsavedResize = false;

    private BlindSpotStatusBarView statusBar;
    private TurnSignalArrowView turnSignalArrowView;

    public BlindSpotFloatingWindowView(Context context, boolean isSetupMode) {
        super(context);
        this.isSetupMode = isSetupMode;
        appConfig = new AppConfig(context);
        windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        init();
    }

    private void init() {
        int layoutRes = appConfig.isMultiviewCarModel()
                ? R.layout.view_blind_spot_floating_multiview
                : R.layout.view_blind_spot_floating;
        LayoutInflater.from(getContext()).inflate(layoutRes, this);
        textureView = findViewById(R.id.blind_spot_texture_view);
        avmImageView = findViewById(R.id.blind_spot_avm_view);
        // 圆角裁切：让内部的预览画面也被裁成圆角，否则会盖住外框圆角。
        View clip = findViewById(R.id.blind_spot_clip);
        if (clip != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            clip.setClipToOutline(true);
            clip.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View v, android.graphics.Outline outline) {
                    float radius = 12f * getResources().getDisplayMetrics().density;
                    outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radius);
                }
            });
        }
        View saveLayout = findViewById(R.id.layout_save_config);
        View saveButton = findViewById(R.id.btn_save_blind_spot_config);
        View rotateButton = findViewById(R.id.btn_rotate_blind_spot);

        statusBar = findViewById(R.id.blind_spot_status_bar);
        turnSignalArrowView = findViewById(R.id.turn_signal_arrow_view);
        
        // 初始化关闭按钮 - 默认隐藏，在setSupervisionMode中控制显示
        TextView closeButton = findViewById(R.id.btn_close_supervision);
        if (closeButton != null) {
            closeButton.setVisibility(View.GONE); // 默认隐藏
            closeButton.setOnClickListener(v -> {
                AppLog.i(TAG, "🎯 关闭按钮被点击，发送广播关闭超视模式");
                try {
                    Context ctx = getContext();
                    Intent intent = new Intent("com.kooo.evcam.SUPERVISION_MODE_CHANGED");
                    intent.putExtra("enabled", false);
                    // 显式设置目标包名，确保广播能被接收
                    intent.setPackage(ctx.getPackageName());
                    ctx.sendBroadcast(intent);
                    AppLog.i(TAG, "🎯 广播已发送: SUPERVISION_MODE_CHANGED, package=" + ctx.getPackageName());
                } catch (Exception e) {
                    AppLog.e(TAG, "发送广播失败: " + e.getMessage());
                }
            });
        } else {
            AppLog.w(TAG, "关闭按钮未找到，无法设置点击监听器");
        }
        
        applyStatusBarStyle();

        // 统一使用转向灯补盲的旋转设置，与转向灯触发时保持一致
        currentRotation = appConfig.getTurnSignalFloatingRotation();
        applyTransformNow();

        if (isSetupMode) {
            saveLayout.setVisibility(View.VISIBLE);
            saveButton.setOnClickListener(v -> {
                hasUnsavedResize = false;
                // 若宽高因矫正旋转而交换过，保存前还原为基础值
                int saveW = params.width;
                int saveH = params.height;
                if (isCurrentlySwapped) {
                    saveW = params.height;
                    saveH = params.width;
                }
                appConfig.setTurnSignalFloatingBounds(params.x, params.y, saveW, saveH);
                appConfig.setTurnSignalFloatingRotation(currentRotation);
                dismiss();
            });
            rotateButton.setOnClickListener(v -> {
                currentRotation = (currentRotation + 90) % 360;
                applyTransformNow();
            });
        }

        // 根据摄像头位置选择配置
        // 超视模式下使用独立保存的尺寸和位置配置
        int initialWidth, initialHeight, initialX, initialY;
        // 23 款单窗口补盲：只有一扇窗，用转向灯补盲配置，不借用为双窗并排设计的超视配置。
        final boolean useBlindSpotBounds = useAvmSource;
        if (useBlindSpotBounds) {
            initialWidth = appConfig.getTurnSignalFloatingWidth();
            initialHeight = appConfig.getTurnSignalFloatingHeight();
            initialX = appConfig.getTurnSignalFloatingX();
            initialY = appConfig.getTurnSignalFloatingY();
            // 23 款画面要旋转 90°，横窗装竖图必然留黑边或裁内容。
            // 这里按旋转后的画面比例重算窗口，保证完整显示且无黑边。
            int[] fitted = AvmRotation.fitWindowSize(1280, 800,
                    AvmRotation.forDirection(cameraPos),
                    getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels);
            if (fitted[0] > 0 && fitted[1] > 0) {
                initialWidth = fitted[0];
                initialHeight = fitted[1];
            }
            // 补盲窗位置：左转贴左侧（避开导航栏），右转贴右侧；都贴底部。
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            if ("left".equals(cameraPos)) {
                initialX = navBarRightEdge() + dpToPx(NAV_GAP_DP);
            } else {
                initialX = Math.max(0, dm.widthPixels - initialWidth - dpToPx(NAV_GAP_DP));
            }
            initialY = Math.max(0, dm.heightPixels - initialHeight - dpToPx(NAV_GAP_DP));
            AppLog.i(TAG, "🎯 init()加载 23 款补盲配置: x=" + initialX + ", y=" + initialY +
                    ", w=" + initialWidth + ", h=" + initialHeight
                    + " rotation=" + AvmRotation.forDirection(cameraPos));
        } else if ("left".equals(cameraPos)) {
            // 左视窗：使用独立保存的尺寸和位置
            initialWidth = appConfig.getSupervisionLeftWidth();
            initialHeight = appConfig.getSupervisionLeftHeight();
            initialX = appConfig.getSupervisionLeftX();
            initialY = appConfig.getSupervisionLeftY();
            AppLog.i(TAG, "🎯 init()加载左视窗配置: x=" + initialX + ", y=" + initialY +
                    ", w=" + initialWidth + ", h=" + initialHeight);
        } else if ("right".equals(cameraPos)) {
            // 右视窗：使用独立保存的尺寸和位置
            initialWidth = appConfig.getSupervisionRightWidth();
            initialHeight = appConfig.getSupervisionRightHeight();
            initialX = appConfig.getSupervisionRightX();
            initialY = appConfig.getSupervisionRightY();
            AppLog.i(TAG, "🎯 init()加载右视窗配置: x=" + initialX + ", y=" + initialY +
                    ", w=" + initialWidth + ", h=" + initialHeight);
        } else {
            // 其他情况使用转向灯补盲配置
            initialWidth = appConfig.getTurnSignalFloatingWidth();
            initialHeight = appConfig.getTurnSignalFloatingHeight();
            initialX = appConfig.getTurnSignalFloatingX();
            initialY = appConfig.getTurnSignalFloatingY();
            AppLog.i(TAG, "🎯 init()加载补盲配置: x=" + initialX + ", y=" + initialY +
                    ", w=" + initialWidth + ", h=" + initialHeight);
        }

        params = new WindowManager.LayoutParams(
                initialWidth,
                initialHeight,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ?
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY :
                        WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = initialX;
        params.y = initialY;

        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture surface, int width, int height) {
                if (useAvmSource) {
                    startAvmPreview();
                    return;
                }
                MultiCameraManager cm = CameraManagerHolder.getInstance().getCameraManager();
                if (cm != null) {
                    SingleCamera camera = cm.getCamera(cameraPos);
                    if (camera != null) {
                        Size previewSize = camera.getPreviewSize();
                        if (previewSize != null) {
                            surface.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
                        }
                    }
                }
                if (cachedSurface != null) cachedSurface.release();
                cachedSurface = new Surface(surface);
                startCameraPreview(cachedSurface);
                applyTransformNow();
            }

            @Override
            public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture surface, int width, int height) {
                applyTransformNow();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture surface) {
                cancelRetryBind();
                stopCameraPreview();
                if (cachedSurface != null) {
                    cachedSurface.release();
                    cachedSurface = null;
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture surface) {
                if (pendingShowAnimation) {
                    pendingShowAnimation = false;
                    if (showAnimFallback != null) {
                        mainHandler.removeCallbacks(showAnimFallback);
                        showAnimFallback = null;
                    }
                    playShowAnimation();
                }
            }
        });
    }

    /**
     * 设置是否为超视模式
     */
    public void setSupervisionMode(boolean supervisionMode) {
        this.isSupervisionMode = supervisionMode;
        // 超视模式下应用圆角
        if (supervisionMode) {
            // 使用post确保视图有尺寸后再应用圆角
            post(() -> {
                applySupervisionCornerRadius();
                AppLog.d(TAG, "🎯 超视模式圆角已应用, view size=" + getWidth() + "x" + getHeight());
            });
            // 设置关闭按钮位置：左画面在右上角，右画面在左上角
            // 设置margin避开圆角区域
            TextView closeButton = findViewById(R.id.btn_close_supervision);
            if (closeButton != null) {
                FrameLayout.LayoutParams layoutParams = (FrameLayout.LayoutParams) closeButton.getLayoutParams();
                int marginOffset = (int) (8 * getContext().getResources().getDisplayMetrics().density); // 8dp偏移量
                if ("right".equals(cameraPos)) {
                    // 右画面：关闭按钮在左上角，往右移动避开圆角
                    layoutParams.gravity = Gravity.TOP | Gravity.START;
                    layoutParams.setMargins(marginOffset, marginOffset, 0, 0);
                } else {
                    // 左画面：关闭按钮在右上角，往左移动避开圆角
                    layoutParams.gravity = Gravity.TOP | Gravity.END;
                    layoutParams.setMargins(0, marginOffset, marginOffset, 0);
                }
                closeButton.setLayoutParams(layoutParams);
            }
        }
        // 更新关闭按钮可见性（如果视图已经添加到窗口）
        if (getParent() != null) {
            updateCloseButtonVisibility();
        }
    }

    /**
     * 重新加载超视模式的位置和大小
     * init()已经根据cameraPos加载了正确的配置，此方法仅用于日志记录
     */
    public void reloadSupervisionBounds() {
        if (params == null || cameraPos == null) return;

        // init()已经根据cameraPos加载了正确的配置，这里只记录日志
        AppLog.d(TAG, "当前超视模式位置大小: camera=" + cameraPos +
                ", x=" + params.x + ", y=" + params.y +
                ", w=" + params.width + ", h=" + params.height);
    }

    /**
     * 应用超视模式圆角
     * 左画面：左边20dp圆角，右边5dp圆角
     * 右画面：右边20dp圆角，左边5dp圆角
     * 
     * 注意：使用setRoundRect而不是setConvexPath，因为某些车机系统不支持setConvexPath
     */
    private void applySupervisionCornerRadius() {
        final float bigRadius = 20 * getContext().getResources().getDisplayMetrics().density; // 20dp
        final float smallRadius = 5 * getContext().getResources().getDisplayMetrics().density; // 5dp
        
        // 设置黑色背景，确保圆角区域显示黑色而不是透明
        setBackgroundColor(android.graphics.Color.BLACK);
        // 确保子视图也被裁剪，防止画面超出圆角
        setClipChildren(true);
        
        // 使用 ViewOutlineProvider 实现圆角裁剪
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int width = view.getWidth();
                int height = view.getHeight();
                if (width == 0 || height == 0) return;
                
                // 使用setRoundRect实现圆角，兼容性更好
                // 左画面：整体使用小圆角(5dp)，但左边区域视觉上会有大圆角效果
                // 右画面：整体使用小圆角(5dp)，但右边区域视觉上会有大圆角效果
                // 为了兼容性，统一使用20dp圆角，与转向灯窗口保持一致
                outline.setRoundRect(0, 0, width, height, bigRadius);
            }
        });
        setClipToOutline(true);
    }

    /**
     * 设置超视模式配对窗口
     * 当一个窗口大小变化时，另一个窗口会同步调整
     */
    public void setSupervisionPartner(BlindSpotFloatingWindowView partner) {
        this.supervisionPartner = partner;
    }

    /**
     * 同步调整大小到配对窗口
     * 等比例缩放，保持两个窗口大小一致
     */
    private void syncSizeToPartner(int newWidth, int newHeight) {
        if (supervisionPartner != null && supervisionPartner.params != null) {
            // 保持配对窗口的X,Y位置不变，只调整大小
            supervisionPartner.params.width = newWidth;
            supervisionPartner.params.height = newHeight;
            try {
                supervisionPartner.windowManager.updateViewLayout(supervisionPartner, supervisionPartner.params);
                // 立即保存配对窗口的配置（确保同步生效）
                if ("left".equals(supervisionPartner.cameraPos)) {
                    appConfig.setSupervisionLeftBounds(
                        supervisionPartner.params.x,
                        supervisionPartner.params.y,
                        supervisionPartner.params.width,
                        supervisionPartner.params.height
                    );
                } else if ("right".equals(supervisionPartner.cameraPos)) {
                    appConfig.setSupervisionRightBounds(
                        supervisionPartner.params.x,
                        supervisionPartner.params.y,
                        supervisionPartner.params.width,
                        supervisionPartner.params.height
                    );
                }
            } catch (Exception e) {
                AppLog.e(TAG, "同步调整配对窗口大小失败: " + e.getMessage());
            }
        }
    }

    /**
     * 同步位置到配对窗口（保持Y坐标一致）
     */
    private void syncPositionToPartner(int newY) {
        if (supervisionPartner != null && supervisionPartner.params != null) {
            // 保持配对窗口的Y坐标与当前窗口一致
            supervisionPartner.params.y = newY;
            try {
                supervisionPartner.windowManager.updateViewLayout(supervisionPartner, supervisionPartner.params);
                // 立即保存配对窗口的位置和大小
                if ("left".equals(supervisionPartner.cameraPos)) {
                    appConfig.setSupervisionLeftBounds(
                        supervisionPartner.params.x,
                        supervisionPartner.params.y,
                        supervisionPartner.params.width,
                        supervisionPartner.params.height
                    );
                } else if ("right".equals(supervisionPartner.cameraPos)) {
                    appConfig.setSupervisionRightBounds(
                        supervisionPartner.params.x,
                        supervisionPartner.params.y,
                        supervisionPartner.params.width,
                        supervisionPartner.params.height
                    );
                }
            } catch (Exception e) {
                AppLog.e(TAG, "同步调整配对窗口位置失败: " + e.getMessage());
            }
        }
    }

    /**
     * 保存超视模式窗口的位置和大小
     */
    private void saveSupervisionBounds() {
        if (params == null) return;

        // 保存当前窗口位置和大小
        if ("left".equals(cameraPos)) {
            appConfig.setSupervisionLeftBounds(params.x, params.y, params.width, params.height);
            AppLog.i(TAG, "🎯💾 保存左视窗: x=" + params.x + ", y=" + params.y +
                    ", w=" + params.width + ", h=" + params.height);
        } else if ("right".equals(cameraPos)) {
            appConfig.setSupervisionRightBounds(params.x, params.y, params.width, params.height);
            AppLog.i(TAG, "🎯💾 保存右视窗: x=" + params.x + ", y=" + params.y +
                    ", w=" + params.width + ", h=" + params.height);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // 超视模式使用与设置模式相同的交互方式（无需长按）
        if (isSupervisionMode) {
            return handleSupervisionTouchDirect(event);
        }
        
        if (!isSetupMode && !isAdjustPreviewMode) return super.onTouchEvent(event);

        float x = event.getRawX();
        float y = event.getRawY();

        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                lastX = x;
                lastY = y;
                initialX = params.x;
                initialY = params.y;
                initialWidth = params.width;
                initialHeight = params.height;

                if (isSetupMode) {
                    float localX = event.getX();
                    float localY = event.getY();
                    int w = getWidth();
                    int h = getHeight();
                    resizeMode = 0;
                    if (localX < RESIZE_THRESHOLD) resizeMode |= 1;
                    if (localX > w - RESIZE_THRESHOLD) resizeMode |= 2;
                    if (localY < RESIZE_THRESHOLD) resizeMode |= 4;
                    if (localY > h - RESIZE_THRESHOLD) resizeMode |= 8;
                    isResizing = resizeMode != 0;
                } else {
                    isResizing = false;
                    resizeMode = 0;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                float dx = x - lastX;
                float dy = y - lastY;

                if (isSetupMode && isResizing) {
                    if ((resizeMode & 1) != 0) {
                        int newWidth = (int) (initialWidth - dx);
                        if (newWidth > 200) {
                            params.width = newWidth;
                            params.x = (int) (initialX + dx);
                        }
                    }
                    if ((resizeMode & 2) != 0) {
                        int newWidth = (int) (initialWidth + dx);
                        if (newWidth > 200) params.width = newWidth;
                    }
                    if ((resizeMode & 4) != 0) {
                        int newHeight = (int) (initialHeight - dy);
                        if (newHeight > 150) {
                            params.height = newHeight;
                            params.y = (int) (initialY + dy);
                        }
                    }
                    if ((resizeMode & 8) != 0) {
                        int newHeight = (int) (initialHeight + dy);
                        if (newHeight > 150) params.height = newHeight;
                    }
                    windowManager.updateViewLayout(this, params);
                } else if (isSetupMode || isAdjustPreviewMode) {
                    params.x = (int) (initialX + dx);
                    params.y = (int) (initialY + dy);
                    windowManager.updateViewLayout(this, params);
                }
                return true;

            case MotionEvent.ACTION_UP:
                if (isResizing) {
                    hasUnsavedResize = true;
                }
                isResizing = false;
                return true;
        }
        return super.onTouchEvent(event);
    }
    
    /**
     * 检查触摸点是否在关闭按钮上
     */
    private boolean isTouchOnCloseButton(float localX, float localY) {
        TextView closeButton = findViewById(R.id.btn_close_supervision);
        if (closeButton == null || closeButton.getVisibility() != View.VISIBLE) {
            return false;
        }
        // 获取关闭按钮在父布局中的位置
        int[] location = new int[2];
        closeButton.getLocationInWindow(location);
        // 转换为相对于当前View的坐标
        int[] parentLocation = new int[2];
        getLocationInWindow(parentLocation);
        float buttonLeft = location[0] - parentLocation[0];
        float buttonTop = location[1] - parentLocation[1];
        float buttonRight = buttonLeft + closeButton.getWidth();
        float buttonBottom = buttonTop + closeButton.getHeight();
        
        return localX >= buttonLeft && localX <= buttonRight 
            && localY >= buttonTop && localY <= buttonBottom;
    }
    
    /**
     * 处理超视模式的触摸事件 - 支持长按调出调整菜单
     */
    private boolean handleSupervisionTouchDirect(MotionEvent event) {
        float x = event.getRawX();
        float y = event.getRawY();
        float localX = event.getX();
        float localY = event.getY();

        // 检查是否点击了关闭按钮区域
        if (isTouchOnCloseButton(localX, localY)) {
            return false;
        }

        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                lastX = x;
                lastY = y;
                initialX = params.x;
                initialY = params.y;
                initialWidth = params.width;
                initialHeight = params.height;
                touchStartX = localX;
                touchStartY = localY;
                touchStartTime = System.currentTimeMillis();
                isLongPress = false;
                isDragging = false;
                
                // 检测是否在边缘（用于缩放）
                int w = getWidth();
                int h = getHeight();
                resizeMode = 0;
                if (localX < RESIZE_THRESHOLD) resizeMode |= 1;
                if (localX > w - RESIZE_THRESHOLD) resizeMode |= 2;
                if (localY < RESIZE_THRESHOLD) resizeMode |= 4;
                if (localY > h - RESIZE_THRESHOLD) resizeMode |= 8;
                isResizing = resizeMode != 0;
                
                // 启动长按检测
                longPressHandler.postDelayed(() -> {
                    isLongPress = true;
                    showSupervisionAdjustDialog();
                }, LONG_PRESS_DURATION);
                
                return true;

            case MotionEvent.ACTION_MOVE:
                float dx = x - lastX;
                float dy = y - lastY;
                float moveDistance = Math.abs(localX - touchStartX) + Math.abs(localY - touchStartY);
                
                // 如果移动距离超过阈值，取消长按
                if (moveDistance > TOUCH_SLOP && !isLongPress) {
                    longPressHandler.removeCallbacksAndMessages(null);
                    isDragging = true;
                }
                
                // 如果在调整模式下，不处理移动
                if (isSupervisionAdjustMode) {
                    return true;
                }

                if (isResizing) {
                    int newWidth = initialWidth;
                    if ((resizeMode & 1) != 0) {
                        newWidth = (int) (initialWidth - dx);
                        if (newWidth > 200) {
                            params.x = (int) (initialX + dx);
                        }
                    } else if ((resizeMode & 2) != 0) {
                        newWidth = (int) (initialWidth + dx);
                    }

                    float aspectRatio = (float) initialHeight / initialWidth;
                    int newHeight = (int) (newWidth * aspectRatio);

                    if (newWidth > 200 && newHeight > 150) {
                        params.width = newWidth;
                        params.height = newHeight;

                        if ((resizeMode & 4) != 0) {
                            int heightDiff = initialHeight - newHeight;
                            params.y = (int) (initialY + heightDiff);
                        }
                    }

                    AppLog.d(TAG, "🎯 调整大小中: camera=" + cameraPos +
                            ", newW=" + newWidth + ", newH=" + newHeight +
                            ", params.x=" + params.x + ", params.y=" + params.y);
                    syncSizeToPartner(params.width, params.height);
                } else if (isDragging) {
                    params.x = (int) (initialX + dx);
                    params.y = (int) (initialY + dy);
                    syncPositionToPartner(params.y);
                }
                
                windowManager.updateViewLayout(this, params);
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                longPressHandler.removeCallbacksAndMessages(null);

                AppLog.i(TAG, "🎯📤 ACTION_UP: isResizing=" + isResizing + ", isDragging=" + isDragging +
                        ", camera=" + cameraPos +
                        ", x=" + params.x + ", y=" + params.y +
                        ", w=" + params.width + ", h=" + params.height);

                // 无论移动还是调整大小，都直接保存
                if (isSupervisionMode) {
                    AppLog.i(TAG, "🎯💾 自动保存位置和大小");
                    saveSupervisionBounds();
                    hasUnsavedResize = true;
                }

                isResizing = false;
                resizeMode = 0;
                isDragging = false;
                isLongPress = false;
                return true;
        }
        return super.onTouchEvent(event);
    }
    
    /**
     * 显示超视模式调整对话框
     */
    private void showSupervisionAdjustDialog() {
        if (supervisionAdjustPanel != null && supervisionAdjustPanel.getParent() != null) {
            return; // 已经在显示
        }
        
        isSupervisionAdjustMode = true;
        
        // 创建调整面板
        Context ctx = getContext();
        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.HORIZONTAL);
        panel.setBackgroundColor(0xCC000000); // 半透明黑色背景
        panel.setPadding(20, 10, 20, 10);
        
        // 重置按钮
        Button resetBtn = new Button(ctx);
        resetBtn.setText("重置");
        resetBtn.setTextColor(Color.WHITE);
        resetBtn.setBackgroundColor(0xFF666666);
        resetBtn.setOnClickListener(v -> {
            resetSupervisionBounds();
            hideSupervisionAdjustPanel();
        });
        
        // 保存按钮
        Button saveBtn = new Button(ctx);
        saveBtn.setText("保存");
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setBackgroundColor(0xFF4CAF50);
        saveBtn.setOnClickListener(v -> {
            // 强制保存当前位置和大小
            AppLog.i(TAG, "🎯 用户点击保存，当前位置: x=" + params.x + ", y=" + params.y +
                    ", w=" + params.width + ", h=" + params.height);
            saveSupervisionBounds();
            hasUnsavedResize = false;

            // 强制同步写入
            appConfig.forceSave();

            // 验证保存是否成功
            int savedX, savedY, savedW, savedH;
            if ("left".equals(cameraPos)) {
                savedX = appConfig.getSupervisionLeftX();
                savedY = appConfig.getSupervisionLeftY();
                savedW = appConfig.getSupervisionLeftWidth();
                savedH = appConfig.getSupervisionLeftHeight();
            } else {
                savedX = appConfig.getSupervisionRightX();
                savedY = appConfig.getSupervisionRightY();
                savedW = appConfig.getSupervisionRightWidth();
                savedH = appConfig.getSupervisionRightHeight();
            }
            AppLog.i(TAG, "🎯 保存后读取验证: x=" + savedX + ", y=" + savedY +
                    ", w=" + savedW + ", h=" + savedH);

            hideSupervisionAdjustPanel();
            Toast.makeText(ctx, "位置和大小已保存", Toast.LENGTH_SHORT).show();
        });
        
        // 关闭按钮
        Button closeBtn = new Button(ctx);
        closeBtn.setText("关闭");
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setBackgroundColor(0xFFF44336);
        closeBtn.setOnClickListener(v -> {
            hideSupervisionAdjustPanel();
        });
        
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        btnParams.setMargins(10, 0, 10, 0);
        
        panel.addView(resetBtn, btnParams);
        panel.addView(saveBtn, btnParams);
        panel.addView(closeBtn, btnParams);
        
        // 添加到窗口
        WindowManager.LayoutParams panelParams = new WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ?
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY :
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        );
        panelParams.gravity = Gravity.CENTER;
        panelParams.y = 200; // 显示在屏幕中间偏下
        
        try {
            windowManager.addView(panel, panelParams);
            supervisionAdjustPanel = panel;
            AppLog.i(TAG, "显示超视模式调整面板");
        } catch (Exception e) {
            AppLog.e(TAG, "显示调整面板失败: " + e.getMessage());
            isSupervisionAdjustMode = false;
        }
    }
    
    /**
     * 隐藏超视模式调整面板
     */
    private void hideSupervisionAdjustPanel() {
        if (supervisionAdjustPanel != null) {
            try {
                windowManager.removeView(supervisionAdjustPanel);
            } catch (Exception e) {
                AppLog.e(TAG, "隐藏调整面板失败: " + e.getMessage());
            }
            supervisionAdjustPanel = null;
        }
        isSupervisionAdjustMode = false;
    }
    
    /**
     * 重置超视模式位置和大小为默认值
     */
    private void resetSupervisionBounds() {
        appConfig.resetSupervisionBounds();

        // 重新加载默认位置
        int newX, newY, newWidth, newHeight;
        if ("left".equals(cameraPos)) {
            newX = appConfig.getSupervisionLeftX();
            newY = appConfig.getSupervisionLeftY();
            newWidth = appConfig.getSupervisionLeftWidth();
            newHeight = appConfig.getSupervisionLeftHeight();
        } else {
            newX = appConfig.getSupervisionRightX();
            newY = appConfig.getSupervisionRightY();
            newWidth = appConfig.getSupervisionRightWidth();
            newHeight = appConfig.getSupervisionRightHeight();
        }

        params.x = newX;
        params.y = newY;
        params.width = newWidth;
        params.height = newHeight;

        windowManager.updateViewLayout(this, params);

        // 同步到配对窗口
        if (supervisionPartner != null) {
            supervisionPartner.reloadSupervisionBounds();
            try {
                supervisionPartner.windowManager.updateViewLayout(supervisionPartner, supervisionPartner.params);
            } catch (Exception e) {
                AppLog.e(TAG, "同步重置配对窗口失败: " + e.getMessage());
            }
        }

        AppLog.i(TAG, "重置超视模式位置大小为默认值");
        Toast.makeText(getContext(), "已重置为默认位置", Toast.LENGTH_SHORT).show();
    }

    /**
     * 仅设置摄像头位置（不触发预览切换）。
     * 用于 show() 前设定初始摄像头，避免 onSurfaceTextureAvailable 使用默认值。
     */
    public void setCameraPos(String cameraPos) {
        this.cameraPos = cameraPos;
        if (useAvmSource) {
            // 23 款：尺寸由 fitWindowSize 按旋转方向自适应，不走超视配置。
            AppLog.d(TAG, "setCameraPos(23 款): camera=" + cameraPos
                    + " rotation=" + AvmRotation.forDirection(cameraPos));
            updateAvmRotation();
            applyTransformNow();
            return;
        }
        // 重新加载对应摄像头的配置（因为init()时cameraPos可能还是默认值）
        reloadSupervisionBoundsForCameraPos();
        // 统一使用转向灯补盲的旋转设置，与转向灯触发时保持一致
        currentRotation = appConfig.getTurnSignalFloatingRotation();
        AppLog.d(TAG, "🎯 setCameraPos更新旋转角度: camera=" + cameraPos + ", rotation=" + currentRotation);
        // 重新应用画面变换，确保使用正确的摄像头配置
        applyTransformNow();
    }

    /**
     * 根据cameraPos重新加载对应的配置
     * 用于在setCameraPos后更新窗口位置和大小
     * 使用独立保存的尺寸和位置
     */
    public void reloadSupervisionBoundsForCameraPos() {
        if (params == null || cameraPos == null) return;

        int newX, newY, newWidth, newHeight;
        if ("left".equals(cameraPos)) {
            newX = appConfig.getSupervisionLeftX();
            newY = appConfig.getSupervisionLeftY();
            newWidth = appConfig.getSupervisionLeftWidth();
            newHeight = appConfig.getSupervisionLeftHeight();
        } else if ("right".equals(cameraPos)) {
            newX = appConfig.getSupervisionRightX();
            newY = appConfig.getSupervisionRightY();
            newWidth = appConfig.getSupervisionRightWidth();
            newHeight = appConfig.getSupervisionRightHeight();
        } else {
            return;
        }

        params.x = newX;
        params.y = newY;
        params.width = newWidth;
        params.height = newHeight;

        // 如果视图已经添加到窗口，立即应用新的布局参数
        if (getParent() != null) {
            try {
                windowManager.updateViewLayout(this, params);
                AppLog.i(TAG, "🎯📥 根据cameraPos重新加载配置并应用: camera=" + cameraPos +
                        ", x=" + newX + ", y=" + newY +
                        ", w=" + newWidth + ", h=" + newHeight);
            } catch (Exception e) {
                AppLog.e(TAG, "更新窗口布局失败: " + e.getMessage());
            }
        } else {
            AppLog.i(TAG, "🎯📥 根据cameraPos重新加载配置(未添加到窗口): camera=" + cameraPos +
                    ", x=" + newX + ", y=" + newY +
                    ", w=" + newWidth + ", h=" + newHeight);
        }
    }

    public void setCamera(String cameraPos) {
        this.cameraPos = cameraPos;
        if (useAvmSource) {
            // 23 款：同一路 AVM 帧，只换关注的视角和旋转角度。
            // 这里不清空 avmImageView：清空会先闪一下黑，再等下一帧才恢复。
            // 直接更新旋转并继续订阅，下一帧到达时自然就是新方向画面。
            startAvmPreview();
            return;
        }
        stopCameraPreview(true); // 切换摄像头时使用紧急模式清除旧surface
        applyTransformNow();

        // 更新 SurfaceTexture 的 buffer size 以匹配新摄像头的预览分辨率
        // 避免 Surface 尺寸与摄像头配置不匹配导致 session 创建失败
        if (textureView.isAvailable()) {
            android.graphics.SurfaceTexture st = textureView.getSurfaceTexture();
            if (st != null) {
                MultiCameraManager cm = CameraManagerHolder.getInstance().getCameraManager();
                if (cm != null) {
                    SingleCamera camera = cm.getCamera(cameraPos);
                    if (camera != null) {
                        Size previewSize = camera.getPreviewSize();
                        if (previewSize != null) {
                            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
                            AppLog.d(TAG, "Updated buffer size to " + previewSize.getWidth() + "x" + previewSize.getHeight() + " for " + cameraPos);
                        }
                    }
                }
            }
        }

        if (textureView.isAvailable() && cachedSurface != null && cachedSurface.isValid()) {
            startCameraPreview(cachedSurface, true);
        } else {
            scheduleRetryBind();
        }
    }

    private void startCameraPreview(Surface surface) {
        startCameraPreview(surface, false);
    }

    private void startCameraPreview(Surface surface, boolean urgent) {
        if (useAvmSource) {
            startAvmPreview();
            return;
        }
        MultiCameraManager cameraManager = CameraManagerHolder.getInstance().getCameraManager();
        if (cameraManager == null) {
            cameraManager = CameraManagerHolder.getInstance().getOrInit(getContext());
            if (cameraManager == null) {
                scheduleRetryBind();
                return;
            }
        }

        currentCamera = cameraManager.getCamera(cameraPos);
        if (currentCamera == null) {
            scheduleRetryBind();
            return;
        }
        // 传递 SurfaceTexture 引用，便于 createCameraPreviewSession 统一设置 buffer 尺寸
        android.graphics.SurfaceTexture st = (textureView != null && textureView.isAvailable()) ? textureView.getSurfaceTexture() : null;
        currentCamera.setMainFloatingSurface(surface, st);

        // 如果摄像头硬件还未打开（后台初始化时不打开），先打开
        if (!currentCamera.isCameraOpened()) {
            AppLog.d(TAG, "Camera not opened yet, opening now for " + cameraPos);
            // 确保前台服务就绪后再打开相机（避免冷启动时 CAMERA_DISABLED）
            final SingleCamera cam = currentCamera;
            CameraForegroundService.whenReady(getContext(), cam::openCamera);
        } else {
            currentCamera.recreateSession(urgent);
        }
        cancelRetryBind();
    }

    private void stopCameraPreview() {
        stopCameraPreview(false);
    }

    private void stopCameraPreview(boolean urgent) {
        if (useAvmSource) {
            stopAvmPreview();
            return;
        }
        if (currentCamera != null) {
            // 立即停止推帧，防止 Surface 销毁后 queueBuffer abandoned 刷屏
            currentCamera.stopRepeatingNow();
            currentCamera.setMainFloatingSurface(null);
            currentCamera.recreateSession(urgent);
            currentCamera = null;
        }
    }

    // ---------------- 23 款：AVM 采集成补盲画面 ----------------

    /** 窗口与左侧导航栏之间的间隙（dp）。 */
    private static final int NAV_GAP_DP = 10;
    /** 车机左侧导航栏宽度（px）。该车机固定 160px，取不到时按默认值。 */
    private static final int DEFAULT_NAV_BAR_WIDTH_PX = 160;

    /**
     * 左侧导航栏的右边缘 X 坐标（px）。
     *
     * <p>VF11-A2 的 CarNavigationBar 固定在 x=0..160，实测窗口位置 [0,0][160,720]，
     * 所以补盲窗从 160 之后开始摆放。
     */
    private int navBarRightEdge() {
        return DEFAULT_NAV_BAR_WIDTH_PX;
    }

    /** 补盲小窗默认 X：左转贴左侧（避开导航栏），右转贴右侧。 */
    private int blindSpotDefaultX(int width) {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        if ("left".equals(cameraPos)) {
            // 左侧有 160px 导航栏，补盲窗放它右边。
            return navBarRightEdge() + dpToPx(NAV_GAP_DP);
        }
        return Math.max(0, screenW - width - dpToPx(NAV_GAP_DP));
    }

    /** 补盲小窗默认 Y：贴屏幕底部。 */
    private int blindSpotDefaultY(int height) {
        int screenH = getResources().getDisplayMetrics().heightPixels;
        return Math.max(0, screenH - height - dpToPx(NAV_GAP_DP));
    }

    /** 23 款无从 Camera2 取环视，改用录制服务同一路 AVM 帧。 */
    private final boolean useAvmSource = AvmBlindSpotSource.isApplicable();
    private ImageView avmImageView;
    /** AVM 画面旋转角度：右转 90°、左转 -90°（270°）。 */
    private int avmRotationDeg;
    /** 最近一帧的尺寸，用于计算旋转后的填充缩放。 */
    private int avmFrameW, avmFrameH;

    /**
     * 按当前方向设置 AVM 画面旋转。
     *
     * <p>23 款环视原图是正的，但补盲窗做成竖长条更贴合车侧视野，所以右转右旋 90°、
     * 左转左旋 90°（即 270°）。窗口尺寸随旋转方向自适应，避免横窗装竖图留黑边。
     */
    private void updateAvmRotation() {
        int deg = AvmRotation.forDirection(cameraPos);
        if (avmRotationDeg == deg) {
            applyAvmImageMatrix();
            return;
        }
        avmRotationDeg = deg;
        AppLog.i(TAG, "AVM 画面旋转=" + deg + "° pos=" + cameraPos);
        applyAvmImageMatrix();
    }

    /**
     * 给 avmImageView 应用「中心旋转 + 等比填充」的 ImageMatrix。
     *
     * <p>先用 fitCenter 的基准缩放，再按旋转后的有效宽高放大到铺满，保证
     * 90°/270° 时不出现黑边、也不把画面拉变形。窗口本身大小不变。
     */
    private void applyAvmImageMatrix() {
        ImageView view = avmImageView;
        if (view == null) return;
        if (avmFrameW <= 0 || avmFrameH <= 0) return;
        // 首帧可能在窗口完成测量前到达，此时 getWidth() 还是 0，
        // 用窗口参数里的目标尺寸兜底，避免矩阵退化成单位阵（画面不缩放不旋转）。
        int vw = view.getWidth();
        int vh = view.getHeight();
        if (vw <= 0 || vh <= 0) {
            if (params == null) return;
            vw = params.width;
            vh = params.height;
        }
        if (vw <= 0 || vh <= 0) return;
        view.setImageMatrix(buildAvmMatrix(avmFrameW, avmFrameH, vw, vh, avmRotationDeg, cameraPos));
    }

    /**
     * 构造 AVM 画面的变换矩阵（View 坐标系）。
     *
     * <p>ImageView 在 scaleType=matrix 时直接使用该矩阵，不额外做居中或缩放，
     * 所以这里自己完成「fitCenter 居中 → 围绕 View 中心放大 → 旋转」：
     * <ol>
     *   <li>把图片缩放并居中放进 View（等效 fitCenter）</li>
     *   <li>旋转后再放大到铺满窗口（cover），保证不留黑边</li>
     * </ol>
     *
     * @param srcW 帧宽，srcH 帧高
     * @param viewW 窗口宽，viewH 窗口高
     * @param deg 旋转角度（顺时针，可为负）
     * @param cam "left" / "right"，决定横向裁哪一侧（车尾方向）
     */
    static android.graphics.Matrix buildAvmMatrix(int srcW, int srcH,
                                                  int viewW, int viewH, int deg,
                                                  String cam) {
        android.graphics.Matrix m = new android.graphics.Matrix();
        if (srcW <= 0 || srcH <= 0 || viewW <= 0 || viewH <= 0) return m;

        // 1) 先按「只保留路面」的窗口裁剪源图：上方天空/远景裁掉，
        //    这样贴到小窗里就是参考画像那种侧后视角，而不是压缩整幅全景。
        float cx = viewW / 2f, cy = viewH / 2f;
        boolean tp = AvmRotation.isQuarterTurn(deg);
        float effW = tp ? srcH : srcW;
        float effH = tp ? srcW : srcH;

        // 目标窗口的宽高比
        float viewAspect = (float) viewW / viewH;
        // 要只显示车尾，源图需要裁掉一半左右宽度再放大，
        // 否则 full width 根本裁不动（源 640x400 比例 1.6 < 窗口 1.78）。
        // CAR_TAIL_KEEP = 0.6 表示只保留 60% 宽度。
        final float keep = ("left".equals(cam) || "right".equals(cam))
                && !AVM_DEBUG_UNDISTORT ? CAR_TAIL_KEEP : 1f;

        float cropW, cropH;
        if (effW / effH > viewAspect) {
            cropH = effH;
            cropW = cropH * viewAspect;
        } else {
            cropW = effW;
            cropH = cropW / viewAspect;
        }
        // 只保留车尾侧的一段宽度（按窗口比例重算高度）
        if (keep < 1f) {
            cropW = effW * keep;
            cropH = Math.min(effH, cropW / viewAspect);
            cropW = cropH * viewAspect;
        }

        // 只取下方区域：把裁剪框下移，让路面占主体（参考画像顶部几乎无天空）。
        float cropTop;  // 相对 effH 的起点
        float maxTop = Math.max(0, effH - cropH);
        cropTop = AVM_DEBUG_UNDISTORT ? 0f : maxTop * AVM_CROP_BIAS;

        // 横向裁剪：只保留车尾方向。
        // 右侧摄像头画面里左边是车头、右边是车尾，所以右转裁掉左侧；
        // 左转镜像处理。这样补盲只看车尾来车，不显示前轮方向。
        float cropLeft = 0f;
        if (!AVM_DEBUG_UNDISTORT) {
            float maxLeft = Math.max(0, effW - cropW);
            if ("right".equals(cam)) {
                cropLeft = maxLeft;              // 右转：裁左留右
            } else if ("left".equals(cam)) {
                cropLeft = 0f;                   // 左转：裁右留左
            } else {
                cropLeft = maxLeft * 0.5f;       // 其他居中
            }
        }

        // 1) fitCenter 基准：把「裁剪后的区域」放进 View
        float fit = Math.min(viewW / cropW, viewH / cropH);
        m.setScale(fit, fit);
        m.postTranslate((viewW - cropW * fit) / 2f - cropLeft * fit,
                (viewH - cropH * fit) / 2f - cropTop * fit);

        // 2) 旋转后需要再放大多少才能铺满（cover）
        boolean tq = AvmRotation.isQuarterTurn(deg);
        float afterW = tq ? cropH * fit : cropW * fit;
        float afterH = tq ? cropW * fit : cropH * fit;
        float boost = Math.max(viewW / Math.max(1f, afterW),
                viewH / Math.max(1f, afterH));
        // 进一步聚焦：在铺满基础上再放大，让车侧路面成为主体。
        boost *= AVM_DEBUG_UNDISTORT ? 1f : AVM_ZOOM;
        m.postScale(boost, boost, cx, cy);

        // 3) 围绕 View 中心旋转
        m.postRotate(AvmRotation.normalizeDeg(deg), cx, cy);
        return m;
    }

    /**
     * 裁剪偏移：0 = 居中裁，1 = 取最下方（路面最多）。
     *
     * <p>补盲要看的是车侧路面和后方来车，参考画像顶部几乎没有天空，
     * 所以取偏下的区域。调大更偏路面，调小保留更多远景。
     */
    /**
     * 裁剪偏移（纵向）：0 = 取上方，1 = 取下方。
     *
     * <p>实测右侧摄像头画面里上方是需要看的区域（车尾方向的路面/来车），
     * 下方是车身，所以取 0（贴顶）。
     */
    private static final float AVM_CROP_BIAS = 0f;

    /**
     * 只保留车尾方向的横向比例。
     *
     * <p>侧视摄像头画面里，车头方向和车尾方向各占一半左右。
     * 补盲只需要看车尾来车，所以只保留 60% 宽度：
     * 右转取右侧 60%（车尾），左转取左侧 60%。
     * 数值越小越聚焦车尾，但视野也会变窄。
     */
    private static final float CAR_TAIL_KEEP = 0.85f;

    /**
     * 额外放大倍数：&gt;1 表示在裁剪基础上再放大，进一步聚焦画面主体。
     *
     * <p>实测画面里车侧路面只占一部分，1.35 倍能把注意力集中到来车方向，
     * 代价是边缘会裁掉一些。想要看得更广就调回 1.0。
     */
    private static final float AVM_ZOOM = 1.0f;

    /**
     * 焦距调试模式：临时关闭裁剪偏移和额外放大，只显示整幅去畸变画面。
     *
     * <p>鱼眼拉直是靠边缘弧线判断效果的，如果同时叠加「裁剪 + 放大」，
     * 边缘被裁掉就看不出变化。调试时置 true 单独验证去畸变。
     */
    private static final boolean AVM_DEBUG_UNDISTORT = false;

    /** 使用 AVM 帧渲染补盲窗；失败时保持空窗，不影响原厂影像。 */
    private void startAvmPreview() {
        if (avmImageView == null) return;
        AppLog.i(TAG, "AVM blind spot start, pos=" + cameraPos);
        // 用 INVISIBLE 而不是 GONE：保持 TextureView 布局，避免 SurfaceTexture 被销毁后不再回调。
        textureView.setVisibility(View.INVISIBLE);
        avmImageView.setVisibility(View.VISIBLE);
        // 按当前方向设置旋转（右转 90°，左转 -90°），窗口尺寸不变。
        updateAvmRotation();
        AvmBlindSpotSource.request(cameraPos);
        if (!avmSubscribed) {
            avmSubscribed = true;
            AvmBlindSpotSource.get(getContext()).start((left, right) -> {
                android.graphics.Bitmap src = "left".equals(cameraPos) ? left : right;
                if (src == null) return;
                // 合并高频帧：主线程已有待处理更新时直接丢弃本帧，避免消息队列堆积。
                if (avmUiPending) return;
                avmUiPending = true;
                // 鱼眼拉直放后台线程做，避免拖慢主线程渲染。
                // src 是录制侧复用的双缓冲，后台处理期间可能被下一帧改写，
                // 所以先拷一份再处理。
                avmUndistortExecutor.execute(() -> {
                    android.graphics.Bitmap bmp = src;
                    if (FisheyeUndistort.ENABLED) {
                        Bitmap out = ensureUndistortBuffer(src);
                        if (out != null && FisheyeUndistort.apply(src, out)) {
                            bmp = out;
                        }
                    }
                    final android.graphics.Bitmap ready = bmp;
                    mainHandler.post(() -> {
                        avmUiPending = false;
                        ImageView view = avmImageView;
                        if (view == null || !avmSubscribed) return;
                        view.setImageBitmap(ready);
                        // 帧尺寸变化时（首次或分辨率切换）重建变换矩阵。
                        if (avmFrameW != ready.getWidth() || avmFrameH != ready.getHeight()) {
                            avmFrameW = ready.getWidth();
                            avmFrameH = ready.getHeight();
                            applyAvmImageMatrix();
                        }
                        // 23 款没有 Surface 回调，首帧到达时补一次显示动效，避免窗口停在 alpha=0。
                        if (pendingShowAnimation) {
                            pendingShowAnimation = false;                            if (showAnimFallback != null) {
                                mainHandler.removeCallbacks(showAnimFallback);
                                showAnimFallback = null;
                            }
                            playShowAnimation();
                        }
                        if (avmFrameCount++ % 50 == 0) {
                            AppLog.d(TAG, "AVM frame " + cameraPos + " "
                                    + ready.getWidth() + "x" + ready.getHeight());
                        }
                    });
                });
            });
        }
        applyTransformNow();
    }

    private boolean avmSubscribed;
    private int avmFrameCount;
    /** 主线程已有一帧待渲染时跳过后续帧，避免消息队列堆积。 */
    private volatile boolean avmUiPending;
    /** 鱼眼拉直的后台执行器（单线程，丢帧不排队）。 */
    private final java.util.concurrent.ExecutorService avmUndistortExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AvmUndistort");
                t.setDaemon(true);
                return t;
            });
    /** 去畸变输出缓冲，按帧尺寸复用。 */
    private android.graphics.Bitmap avmUndistortBuffer;

    /** 确保去畸变输出缓冲与源帧同尺寸。 */
    private android.graphics.Bitmap ensureUndistortBuffer(android.graphics.Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        android.graphics.Bitmap buf = avmUndistortBuffer;
        if (buf == null || buf.isRecycled()
                || buf.getWidth() != w || buf.getHeight() != h) {
            try {
                buf = android.graphics.Bitmap.createBitmap(w, h,
                        android.graphics.Bitmap.Config.ARGB_8888);
                avmUndistortBuffer = buf;
            } catch (Throwable t) {
                return null;
            }
        }
        return buf;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // 窗口尺寸变化后按新尺寸重算旋转填充矩阵。
        if (useAvmSource) applyAvmImageMatrix();
    }

    private void stopAvmPreview() {
        if (avmSubscribed) {
            avmSubscribed = false;
            AvmBlindSpotSource.get(getContext()).stop();
        }
        AvmBlindSpotSource.release();
        if (avmImageView != null) avmImageView.setImageDrawable(null);
    }

    public void show() {
        AppLog.i(TAG, "show() useAvmSource=" + useAvmSource + " pos=" + cameraPos);
        try {
            if (this.getParent() == null) {
                boolean animEnabled = appConfig.isFloatingWindowAnimationEnabled();

                // 等待首帧画面到达后再显示，避免黑屏闪烁
                if (animEnabled) {
                    setScaleX(0.85f);
                    setScaleY(0.85f);
                }
                params.alpha = 0f;
                pendingShowAnimation = true;

                try {
                    windowManager.addView(this, params);
                } catch (Throwable t) {
                    AppLog.e(TAG, "addView failed", t);
                    return;
                }
                if (isAdjustPreviewMode) {
                    moveToAdjustPreviewDefaultPosition();
                }
                // 23 款：没有 Camera2 Surface 回调，显示后直接接入 AVM 预览帧。
                if (useAvmSource) {
                    startAvmPreview();
                }
                applyTransformNow();
                
                // 视图添加到窗口后，更新关闭按钮可见性
                updateCloseButtonVisibility();

                // 安全超时：如果摄像头迟迟没有推帧，最多等 150ms 后也直接显示
                // 减少等待时间以加快补盲画面显示速度（从300ms优化到150ms）
                showAnimFallback = () -> {
                    if (pendingShowAnimation) {
                        pendingShowAnimation = false;
                        playShowAnimation();
                    }
                };
                mainHandler.postDelayed(showAnimFallback, 150);
            }
        } catch (Exception e) {
            AppLog.e(TAG, "Error showing blind spot floating window: " + e.getMessage());
        }
    }
    
    /**
     * 更新关闭按钮可见性
     */
    private void updateCloseButtonVisibility() {
        TextView closeButton = findViewById(R.id.btn_close_supervision);
        if (closeButton != null) {
            closeButton.setVisibility(isSupervisionMode ? View.VISIBLE : View.GONE);
            AppLog.d(TAG, "更新关闭按钮可见性: " + isSupervisionMode + ", 按钮=" + closeButton);
        } else {
            AppLog.w(TAG, "关闭按钮未找到!");
        }
    }

    private void playShowAnimation() {
        boolean animEnabled = appConfig.isFloatingWindowAnimationEnabled();

        if (!animEnabled) {
            // 无动效：直接显示
            setScaleX(1f);
            setScaleY(1f);
            params.alpha = 1f;
            try {
                if (getParent() != null) {
                    windowManager.updateViewLayout(BlindSpotFloatingWindowView.this, params);
                }
            } catch (Exception e) {}
            return;
        }

        // 有动效：缩放 + 淡入
        if (windowAnimator != null) windowAnimator.cancel();
        windowAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f);
        windowAnimator.setDuration(100);
        windowAnimator.setInterpolator(new android.view.animation.DecelerateInterpolator(1.5f));
        windowAnimator.addUpdateListener(animation -> {
            float val = (float) animation.getAnimatedValue();
            setScaleX(0.85f + 0.15f * val);
            setScaleY(0.85f + 0.15f * val);
            params.alpha = val;
            try {
                if (getParent() != null) {
                    windowManager.updateViewLayout(BlindSpotFloatingWindowView.this, params);
                }
            } catch (Exception e) {}
        });
        windowAnimator.start();
    }

    public void applyTransformNow() {
        // 矫正旋转更接近竖屏时，悬浮窗宽高互换，让画面自然填满不裁切
        int correctionRotation = 0;
        if (appConfig.isBlindSpotCorrectionEnabled() && cameraPos != null) {
            correctionRotation = appConfig.getBlindSpotCorrectionRotation(cameraPos);
        }

        // 根据模式选择尺寸配置
        int baseW, baseH;
        if (isSupervisionMode) {
            // 超视模式下使用独立保存的尺寸
            if ("left".equals(cameraPos)) {
                baseW = appConfig.getSupervisionLeftWidth();
                baseH = appConfig.getSupervisionLeftHeight();
            } else if ("right".equals(cameraPos)) {
                baseW = appConfig.getSupervisionRightWidth();
                baseH = appConfig.getSupervisionRightHeight();
            } else {
                baseW = appConfig.getTurnSignalFloatingWidth();
                baseH = appConfig.getTurnSignalFloatingHeight();
            }
        } else {
            // 转向灯模式使用补盲画面尺寸
            baseW = appConfig.getTurnSignalFloatingWidth();
            baseH = appConfig.getTurnSignalFloatingHeight();
        }

        boolean shouldSwap = BlindSpotCorrection.isCloserToPortrait(correctionRotation);
        isCurrentlySwapped = shouldSwap;
        int targetW = shouldSwap ? baseH : baseW;
        int targetH = shouldSwap ? baseW : baseH;

        // 23 款：窗口尺寸跟随设定，固定在右下角，不遮挡主画面。
        if (useAvmSource) {
            int[] fitted = AvmRotation.fitWindowSize(1280, 800, avmRotationDeg,
                    getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels);
            if (fitted[0] > 0 && fitted[1] > 0) {
                targetW = fitted[0];
                targetH = fitted[1];
                if (params != null) {
                    params.x = blindSpotDefaultX(targetW);
                    params.y = blindSpotDefaultY(targetH);
                }
            }
        }

        // 用户正在拖动缩放或有未保存的缩放时，不覆盖 params，以免打断手势或丢失调整
        if (!isResizing && !hasUnsavedResize && params != null
                && (params.width != targetW || params.height != targetH
                    || (useAvmSource && params.x != blindSpotDefaultX(targetW)))) {
            params.width = targetW;
            params.height = targetH;
            try {
                if (getParent() != null) {
                    windowManager.updateViewLayout(this, params);
                }
            } catch (Exception e) {
                // Ignore
            }
        }

        BlindSpotCorrection.apply(textureView, appConfig, cameraPos, currentRotation, isCurrentlySwapped);
    }

    public void enableAdjustPreviewMode() {
        isAdjustPreviewMode = true;
        if (params != null) {
            int targetW = dpToPx(320);
            int targetH = dpToPx(180);
            if (targetW > 0 && targetH > 0) {
                params.width = targetW;
                params.height = targetH;
            }
        }
        moveToAdjustPreviewDefaultPosition();
    }

    private void moveToAdjustPreviewDefaultPosition() {
        if (params == null) return;
        DisplayMetrics metrics = new DisplayMetrics();
        try {
            windowManager.getDefaultDisplay().getRealMetrics(metrics);
        } catch (Exception e) {
            metrics = getResources().getDisplayMetrics();
        }
        int margin = dpToPx(16);
        int w = params.width > 0 ? params.width : dpToPx(320);
        int h = params.height > 0 ? params.height : dpToPx(180);
        int x = metrics.widthPixels - w - margin;
        int y = metrics.heightPixels - h - margin;
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        setPosition(x, y);
    }

    public void setPosition(int x, int y) {
        if (params == null) return;
        params.x = x;
        params.y = y;
        if (getParent() != null) {
            try {
                windowManager.updateViewLayout(this, params);
            } catch (Exception e) {
                // Ignore
            }
        }
    }

    private int dpToPx(int dp) {
        float density = getResources().getDisplayMetrics().density;
        return Math.round(dp * density);
    }

    public void dismiss() {
        cancelRetryBind();
        stopCameraPreview();
        pendingShowAnimation = false;
        if (showAnimFallback != null) {
            mainHandler.removeCallbacks(showAnimFallback);
            showAnimFallback = null;
        }

        if (getParent() == null) return;

        boolean animEnabled = appConfig.isFloatingWindowAnimationEnabled();

        if (!animEnabled) {
            // 无动效：直接移除
            params.alpha = 1f;
            try {
                windowManager.removeView(this);
            } catch (Exception e) {}
            return;
        }

        // 关闭动效：缩放 + 淡出
        if (windowAnimator != null) {
            windowAnimator.cancel();
            windowAnimator = null;
        }
        windowAnimator = android.animation.ValueAnimator.ofFloat(1f, 0f);
        windowAnimator.setDuration(100);
        windowAnimator.setInterpolator(new android.view.animation.AccelerateInterpolator(1.5f));
        windowAnimator.addUpdateListener(animation -> {
            float val = (float) animation.getAnimatedValue();
            setScaleX(0.85f + 0.15f * val);
            setScaleY(0.85f + 0.15f * val);
            params.alpha = val;
            try {
                if (getParent() != null) {
                    windowManager.updateViewLayout(BlindSpotFloatingWindowView.this, params);
                }
            } catch (Exception e1) {}
        });
        windowAnimator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                params.alpha = 1f;
                try {
                    if (getParent() != null) {
                        windowManager.removeView(BlindSpotFloatingWindowView.this);
                    }
                } catch (Exception e) {}
                windowAnimator = null;
            }
        });
        windowAnimator.start();
    }

    private void scheduleRetryBind() {
        if (useAvmSource) {
            // 23 款不绑定 Camera2 Surface，避免反复尝试打开环视摄像头。
            startAvmPreview();
            return;
        }
        cancelRetryBind();
        retryBindCount++;
        long delayMs;
        if (retryBindCount <= 10) {
            delayMs = 500;
        } else if (retryBindCount <= 30) {
            delayMs = 1000;
        } else {
            delayMs = 3000;
        }
        retryBindRunnable = () -> {
            if (getParent() == null) return;
            if (textureView == null || !textureView.isAvailable()) {
                scheduleRetryBind();
                return;
            }
            if (cachedSurface == null || !cachedSurface.isValid()) {
                android.graphics.SurfaceTexture st = textureView.getSurfaceTexture();
                if (st == null) {
                    scheduleRetryBind();
                    return;
                }
                if (cachedSurface != null) {
                    try { cachedSurface.release(); } catch (Exception e) {}
                }
                cachedSurface = new Surface(st);
            }
            startCameraPreview(cachedSurface);
        };
        mainHandler.postDelayed(retryBindRunnable, delayMs);
    }

    private void cancelRetryBind() {
        if (retryBindRunnable != null) {
            mainHandler.removeCallbacks(retryBindRunnable);
            retryBindRunnable = null;
        }
        retryBindCount = 0;
    }

    private void applyStatusBarStyle() {
        if (statusBar == null) return;
        int style = appConfig.getBlindSpotStatusBarStyle();
        if (style == BlindSpotStatusBarView.STYLE_OFF) {
            statusBar.setVisibility(View.GONE);
        } else {
            statusBar.setVisibility(View.VISIBLE);
            statusBar.setAnimationStyle(style);
            statusBar.setEffectColor(appConfig.getBlindSpotStatusBarColor());
            int alpha = (int) (appConfig.getBlindSpotStatusBarBgOpacity() / 100f * 255);
            statusBar.setBackgroundColor(android.graphics.Color.argb(alpha, 0x1A, 0x1A, 0x1A));
        }
    }

    public void updateStatusLabel(String cameraPos) {
        if (statusBar != null) {
            applyStatusBarStyle();
            statusBar.setDirection(cameraPos);
        }
    }

    /**
     * 显示转向箭头
     * @param direction "left" 表示左转，"right" 表示右转
     */
    public void showTurnSignalArrow(String direction) {
        if (turnSignalArrowView != null) {
            turnSignalArrowView.showArrow(direction);
        }
    }

    /**
     * 隐藏转向箭头
     */
    public void hideTurnSignalArrow() {
        if (turnSignalArrowView != null) {
            turnSignalArrowView.hideArrow();
        }
    }

    /**
     * 更新悬浮窗位置和大小
     * @param x X坐标
     * @param y Y坐标
     * @param width 宽度
     * @param height 高度
     */
    public void updateBounds(int x, int y, int width, int height) {
        if (params != null && windowManager != null) {
            params.x = x;
            params.y = y;
            params.width = width;
            params.height = height;
            try {
                windowManager.updateViewLayout(this, params);
            } catch (Exception e) {
                AppLog.e(TAG, "更新悬浮窗位置失败: " + e.getMessage());
            }
        }
    }

    /**
     * 重新启动摄像头预览（用于应用从后台返回前台时）
     */
    public void restartCameraPreview() {
        AppLog.i(TAG, "重新启动摄像头预览: " + cameraPos);
        if (useAvmSource) {
            if (avmImageView != null) avmImageView.setImageDrawable(null);
            startAvmPreview();
            return;
        }
        if (textureView != null && textureView.isAvailable()) {
            if (cachedSurface != null) {
                cachedSurface.release();
                cachedSurface = null;
            }
            cachedSurface = new Surface(textureView.getSurfaceTexture());
            startCameraPreview(cachedSurface);
        } else {
            AppLog.w(TAG, "TextureView 不可用，无法重新启动预览");
        }
    }
}
