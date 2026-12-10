package com.theproknightgamer.skein.core;

/** Uses real threads and the same parking flag as the production worker. */
public final class TickContext {
    public static final class Worker extends Thread {
        private static final java.lang.invoke.VarHandle PARKED;

        static {
            try {
                PARKED = java.lang.invoke.MethodHandles.lookup().findVarHandle(Worker.class, "parked", boolean.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        public volatile boolean parked;
        /** How long this worker spins for work before parking; only it reads or writes this. See {@link SkeinPool}. */
        int spinBudget = 256;

        public Worker(Runnable body, String name) {
            super(body, name);
            setDaemon(true);
        }

        boolean takeParked() {
            return PARKED.compareAndSet(this, true, false);
        }
    }

    static void reportStuck(Worker[] workers) {
    }
}
