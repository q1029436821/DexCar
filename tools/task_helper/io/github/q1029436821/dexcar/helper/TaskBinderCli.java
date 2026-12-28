package io.github.q1029436821.dexcar.helper;

import android.os.IBinder;
import android.os.Parcel;
import java.lang.reflect.Method;

/** Runs under shell (uid 2000): minimizes a Samsung DeX task through IMultiTaskingBinder. */
public final class TaskBinderCli {
    private static final String ATM_DESCRIPTOR = "android.app.IActivityTaskManager";
    private static final String MTB_DESCRIPTOR = "com.samsung.android.multiwindow.IMultiTaskingBinder";
    private static final int TX_GET_MULTI_TASKING_BINDER = 1;
    private static final int TX_MINIMIZE_TASK_BY_ID = 34;

    public static void main(String[] args) {
        try {
            if (args.length < 2 || !"minimize".equals(args[0])) {
                System.out.println("usage: minimize <taskId>");
                System.exit(2);
            }
            int taskId = Integer.parseInt(args[1]);
            boolean ok = minimize(taskId);
            System.out.println("minimize=" + ok);
            System.exit(ok ? 0 : 3);
        } catch (Throwable t) {
            System.out.println("error=" + t.getClass().getSimpleName() + ":" + t.getMessage());
            System.exit(4);
        }
    }

    private static boolean minimize(int taskId) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method getService = sm.getMethod("getService", String.class);
        IBinder atm = (IBinder) getService.invoke(null, "activity_task");
        if (atm == null) return false;

        Parcel p1 = Parcel.obtain();
        Parcel r1 = Parcel.obtain();
        IBinder mtb;
        try {
            p1.writeInterfaceToken(ATM_DESCRIPTOR);
            atm.transact(TX_GET_MULTI_TASKING_BINDER, p1, r1, 0);
            r1.readException();
            mtb = r1.readStrongBinder();
        } finally {
            p1.recycle();
            r1.recycle();
        }
        if (mtb == null) return false;

        Parcel p2 = Parcel.obtain();
        Parcel r2 = Parcel.obtain();
        try {
            p2.writeInterfaceToken(MTB_DESCRIPTOR);
            p2.writeInt(taskId);
            mtb.transact(TX_MINIMIZE_TASK_BY_ID, p2, r2, 0);
            r2.readException();
            return r2.readBoolean();
        } finally {
            p2.recycle();
            r2.recycle();
        }
    }
}
