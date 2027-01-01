package me.venkatesh.saveobsidian;

/** Initializes private metadata tracking for activities, services and worker-only launches. */
public final class SparkboxApplication extends android.app.Application {
    @Override public void onCreate() {
        super.onCreate();
        if (android.os.Process.myUid() != getApplicationInfo().uid || android.os.Build.VERSION.SDK_INT >= 28 && !getPackageName().equals(getProcessName())) return;
        Metrics.configure(new java.io.File(getFilesDir(), "metrics.jsonl"), getSharedPreferences("metrics", 0).getBoolean("enabled", true));
        new Thread(() -> { Metrics.prune(); Tracking.prune(this); }, "statistics-retention").start();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_BACKGROUND) LocalAsr.unload();
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        LocalAsr.unload();
    }
}
