package io.github.kev1nweng.nothingkit.legacy;

public final class XC_LoadPackage {
    public static final class LoadPackageParam {
        public final String packageName;
        public final ClassLoader classLoader;

        public LoadPackageParam(String packageName, ClassLoader classLoader) {
            this.packageName = packageName;
            this.classLoader = classLoader;
        }
    }
}
