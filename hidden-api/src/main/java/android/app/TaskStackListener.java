package android.app;

/** Compile-only signature; the device supplies the real Binder callback class. */
public abstract class TaskStackListener {
    public void onTaskStackChanged() {}
}
