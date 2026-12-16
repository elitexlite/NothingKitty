package io.github.kev1nweng.nothingkit.legacy;

/** The callback compatibility layer used by the bundled icon hooks. */
public abstract class XC_MethodHook {
    public static final class MethodHookParam {
        public Object thisObject;
        public Object[] args;
        private Object result;
        boolean returnEarly;

        public Object getResult() {
            return result;
        }

        public void setResult(Object value) {
            result = value;
            returnEarly = true;
        }
    }

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}
}
