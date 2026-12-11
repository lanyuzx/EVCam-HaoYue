import android.content.Context;
import java.io.File;
import java.lang.reflect.Method;
import com.kooo.evcam.EvsHookShareController;

/** 仅在模拟器 app_process 中执行；不打入 App，不控制实车引擎。 */
@SuppressWarnings("deprecation")
public final class RecoveryBench {
    public static void main(String[] args) throws Exception {
        android.os.Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object instance = thread.getMethod("systemMain").invoke(null);
        Method getContext = thread.getMethod("getSystemContext");
        Context system = (Context) getContext.invoke(instance);
        Context base = system.createPackageContext("com.kooo.evcam",
                Context.CONTEXT_IGNORE_SECURITY);
        Context context = new android.content.ContextWrapper(base) {
            @Override public Context getApplicationContext() { return this; }
        };
        File marker = new File(context.getCacheDir(), "evs_hook_takeover.marker");
        if (args.length > 0 && "preflight".equals(args[0])) {
            marker.delete();
            com.kooo.evcam.EvsCommandResult probe =
                    com.kooo.evcam.EvsCaptureStarter.runControlCommand(context,
                            "test \"$(id -u)\" = 0 && echo ROOT_READY", true);
            if (probe.ok) throw new AssertionError("scenario requires injected control failure");
            boolean started = new EvsHookShareController(context).start();
            if (started || marker.exists()) throw new AssertionError("failed preflight took over");
            System.out.println("PASS R08 failed root preflight leaves no takeover marker");
        } else {
            marker.createNewFile();
            boolean restored = new EvsHookShareController(context).restoreIfHooked();
            if (restored || !marker.isFile()) throw new AssertionError("failed restore lost marker");
            System.out.println("PASS R01 failed restore keeps marker and returns false");
            // 让真实重试线程至少运行一次。
            Thread.sleep(3000);
            if (!marker.isFile()) throw new AssertionError("retry lost marker");
            System.out.println("PASS retry failure still keeps marker");
        }
        System.exit(0);
    }
}
