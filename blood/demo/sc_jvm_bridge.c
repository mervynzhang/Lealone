#include "sc_jni_min.h"
#include <dirent.h>
#include <errno.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

static JavaVM *g_vm = NULL;
static void *g_jvm_lib = NULL;
static char g_configured_libjvm[PATH_MAX] = "";
static char g_loaded_libjvm[PATH_MAX] = "";
static char g_last_error[512] = "";
static int g_last_rc = 0;

static void sc_set_error(const char *msg) {
    if (msg == NULL)
        msg = "";
    snprintf(g_last_error, sizeof(g_last_error), "%s", msg);
}

static int sc_is_file(const char *path) {
    struct stat st;
    return path != NULL && path[0] != '\0' && stat(path, &st) == 0 && S_ISREG(st.st_mode);
}

static int sc_try_file(const char *path, char *out, size_t out_len) {
    if (!sc_is_file(path))
        return 0;
    char resolved[PATH_MAX];
    const char *use = path;
    if (realpath(path, resolved) != NULL)
        use = resolved;
    size_t n = strlen(use);
    if (n + 1 > out_len)
        return 0;
    memcpy(out, use, n + 1);
    return 1;
}

static int sc_try_home(const char *home, char *out, size_t out_len) {
    if (home == NULL || home[0] == '\0')
        return 0;
    static const char *suffixes[] = {
        "/lib/server/libjvm.so",
        "/lib/server/libjvm.dylib",
        "/jre/lib/server/libjvm.so",
        "/jre/lib/server/libjvm.dylib",
        "/jre/lib/amd64/server/libjvm.so",
        "/jre/lib/i386/server/libjvm.so",
        "/lib/amd64/server/libjvm.so",
        "/server/libjvm.so",
        "/libjvm.so",
        "/libjvm.dylib",
        NULL
    };
    char cand[PATH_MAX];
    for (int i = 0; suffixes[i] != NULL; i++) {
        if (snprintf(cand, sizeof(cand), "%s%s", home, suffixes[i]) >= (int)sizeof(cand))
            continue;
        if (sc_try_file(cand, out, out_len))
            return 1;
    }
    return 0;
}

static int sc_try_path_value(const char *value, char *out, size_t out_len) {
    if (value == NULL || value[0] == '\0')
        return 0;
    if (sc_try_file(value, out, out_len))
        return 1;
    return sc_try_home(value, out, out_len);
}

static int sc_home_from_tool(const char *tool_path, char *home, size_t home_len) {
    char resolved[PATH_MAX];
    if (realpath(tool_path, resolved) == NULL)
        return 0;
    char *bin = strstr(resolved, "/bin/");
    if (bin != NULL) {
        size_t n = (size_t)(bin - resolved);
        if (n + 1 > home_len)
            return 0;
        memcpy(home, resolved, n);
        home[n] = '\0';
        return 1;
    }
    /* Also accept a path ending in /bin. */
    size_t n = strlen(resolved);
    if (n > 4 && strcmp(resolved + n - 4, "/bin") == 0) {
        if (n - 4 + 1 > home_len)
            return 0;
        memcpy(home, resolved, n - 4);
        home[n - 4] = '\0';
        return 1;
    }
    return 0;
}

static int sc_find_in_path(const char *exe, char *out, size_t out_len) {
    const char *path_env = getenv("PATH");
    if (path_env == NULL || path_env[0] == '\0')
        return 0;
    char *copy = strdup(path_env);
    if (copy == NULL)
        return 0;
    int found = 0;
    char *save = NULL;
    for (char *dir = strtok_r(copy, ":", &save); dir != NULL; dir = strtok_r(NULL, ":", &save)) {
        char tool[PATH_MAX];
        char home[PATH_MAX];
        const char *d = dir[0] == '\0' ? "." : dir;
        if (snprintf(tool, sizeof(tool), "%s/%s", d, exe) >= (int)sizeof(tool))
            continue;
        if (access(tool, X_OK) != 0)
            continue;
        if (sc_home_from_tool(tool, home, sizeof(home)) && sc_try_home(home, out, out_len)) {
            found = 1;
            break;
        }
    }
    free(copy);
    return found;
}

static int sc_scan_jvm_dirs(char *out, size_t out_len) {
    static const char *roots[] = {
        "/usr/lib/jvm",
        "/usr/lib64/jvm",
        "/usr/lib/java",
        "/opt/java",
        "/Library/Java/JavaVirtualMachines",
        NULL
    };
    for (int r = 0; roots[r] != NULL; r++) {
        DIR *dir = opendir(roots[r]);
        if (dir == NULL)
            continue;
        struct dirent *ent;
        while ((ent = readdir(dir)) != NULL) {
            if (ent->d_name[0] == '.')
                continue;
            char base[PATH_MAX];
            if (snprintf(base, sizeof(base), "%s/%s", roots[r], ent->d_name) >= (int)sizeof(base))
                continue;
            if (sc_try_home(base, out, out_len)) {
                closedir(dir);
                return 1;
            }
            char mac_home[PATH_MAX];
            if (snprintf(mac_home, sizeof(mac_home), "%s/Contents/Home", base) < (int)sizeof(mac_home)
                && sc_try_home(mac_home, out, out_len)) {
                closedir(dir);
                return 1;
            }
        }
        closedir(dir);
    }
    return 0;
}

static int sc_resolve_libjvm(char *out, size_t out_len) {
    if (g_configured_libjvm[0] != '\0') {
        if (sc_try_path_value(g_configured_libjvm, out, out_len))
            return 1;
        sc_set_error("configured libjvm path not found");
        return 0;
    }
    const char *env_libjvm = getenv("BLOOD_LIBJVM");
    if (env_libjvm != NULL && env_libjvm[0] != '\0') {
        if (sc_try_path_value(env_libjvm, out, out_len))
            return 1;
        sc_set_error("BLOOD_LIBJVM path not found");
        return 0;
    }
    const char *env_home = getenv("JAVA_HOME");
    if (env_home != NULL && env_home[0] != '\0' && sc_try_home(env_home, out, out_len))
        return 1;
    const char *jdk_home = getenv("JDK_HOME");
    if (jdk_home != NULL && jdk_home[0] != '\0' && sc_try_home(jdk_home, out, out_len))
        return 1;
    if (sc_find_in_path("javac", out, out_len) || sc_find_in_path("java", out, out_len))
        return 1;
    if (sc_scan_jvm_dirs(out, out_len))
        return 1;
    sc_set_error("libjvm not found; set BLOOD_LIBJVM or JAVA_HOME");
    return 0;
}

static int sc_validate_configured(void) {
    if (g_configured_libjvm[0] == '\0')
        return 0;
    char tmp[PATH_MAX];
    if (sc_try_path_value(g_configured_libjvm, tmp, sizeof(tmp)))
        return 0;
    sc_set_error("configured libjvm path not found");
    g_last_rc = -10;
    return 1;
}

static int ensure_jvm(void) {
    if (g_vm != NULL)
        return 0;
    char path[PATH_MAX];
    if (!sc_resolve_libjvm(path, sizeof(path))) {
        g_last_rc = -1;
        return g_last_rc;
    }
    void *lib = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (lib == NULL) {
        const char *err = dlerror();
        sc_set_error(err != NULL ? err : "dlopen(libjvm) failed");
        g_last_rc = -2;
        return g_last_rc;
    }
    ScJniCreateJavaVM create_vm = (ScJniCreateJavaVM)dlsym(lib, "JNI_CreateJavaVM");
    if (create_vm == NULL) {
        sc_set_error("libjvm missing JNI_CreateJavaVM");
        dlclose(lib);
        g_last_rc = -3;
        return g_last_rc;
    }
    JavaVMInitArgs args;
    JavaVMOption opts[2];
    opts[0].optionString = "-Dfile.encoding=UTF-8";
    opts[1].optionString = "-Xmx512m";
    args.version = JNI_VERSION_1_8;
    args.nOptions = 2;
    args.options = opts;
    args.ignoreUnrecognized = JNI_FALSE;
    JNIEnv *env = NULL;
    jint rc = create_vm(&g_vm, (void **)&env, (void *)&args);
    if (rc != JNI_OK) {
        g_vm = NULL;
        dlclose(lib);
        char msg[128];
        snprintf(msg, sizeof(msg), "JNI_CreateJavaVM failed: %d", (int)rc);
        sc_set_error(msg);
        g_last_rc = -4;
        return g_last_rc;
    }
    g_jvm_lib = lib;
    snprintf(g_loaded_libjvm, sizeof(g_loaded_libjvm), "%s", path);
    g_last_rc = 0;
    return 0;
}

static JNIEnv *cur_env(void) {
    if (g_vm == NULL)
        return NULL;
    JNIEnv *env = NULL;
    jint rc = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_8);
    if (rc == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, (void **)&env, NULL) != JNI_OK)
            return NULL;
    } else if (rc != JNI_OK) {
        return NULL;
    }
    return env;
}

int32_t sc_jvm_configure(const uint8_t *path, size_t paths_len) {
    if (paths_len >= sizeof(g_configured_libjvm))
        return -1;
    if (paths_len > 0)
        memcpy(g_configured_libjvm, path, paths_len);
    g_configured_libjvm[paths_len] = '\0';
    g_last_rc = 0;
    sc_set_error("");
    return 0;
}

int32_t sc_jvm_discover(uint8_t *out_buf, size_t out_len) {
    char path[PATH_MAX];
    if (!sc_resolve_libjvm(path, sizeof(path)))
        return -1;
    size_t n = strlen(path);
    if (n > out_len)
        return -2;
    if (n > 0)
        memcpy(out_buf, path, n);
    return (int32_t)n;
}

int32_t sc_jvm_last_error(uint8_t *out_buf, size_t out_len) {
    size_t n = strlen(g_last_error);
    if (n > out_len)
        n = out_len;
    if (n > 0)
        memcpy(out_buf, g_last_error, n);
    return (int32_t)n;
}

static char *slice_cstr(const uint8_t *p, size_t n) {
    char *s = (char *)malloc(n + 1);
    if (s == NULL)
        return NULL;
    if (n > 0)
        memcpy(s, p, n);
    s[n] = '\0';
    return s;
}

static int jstr(JNIEnv *env, const uint8_t *p, size_t n, jstring *out) {
    char *s = slice_cstr(p, n);
    if (s == NULL)
        return -1;
    jstring js = (*env)->NewStringUTF(env, s);
    free(s);
    if (js == NULL)
        return -1;
    *out = js;
    return 0;
}

static int exc(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return 1;
    }
    return 0;
}

static void sc_record_exception(JNIEnv *env, const char *context) {
    if (!(*env)->ExceptionCheck(env))
        return;
    jthrowable ex = (*env)->ExceptionOccurred(env);
    (*env)->ExceptionClear(env);
    if (ex == NULL) {
        sc_set_error(context);
        return;
    }
    jclass exCls = (*env)->GetObjectClass(env, ex);
    jmethodID toString = exCls != NULL
        ? (*env)->GetMethodID(env, exCls, "toString", "()Ljava/lang/String;") : NULL;
    jstring msg = toString != NULL ? (jstring)(*env)->CallObjectMethod(env, ex, toString) : NULL;
    if (msg != NULL && !exc(env)) {
        const char *utf = (*env)->GetStringUTFChars(env, msg, NULL);
        if (utf != NULL) {
            char buf[512];
            snprintf(buf, sizeof(buf), "%s: %s", context, utf);
            sc_set_error(buf);
            (*env)->ReleaseStringUTFChars(env, msg, utf);
            return;
        }
    }
    exc(env);
    sc_set_error(context);
}

static char **split_lines(const char *text, size_t *count) {
    size_t n = 1;
    for (size_t i = 0; text[i] != '\0'; i++)
        if (text[i] == '\n')
            n++;
    char **out = (char **)calloc(n, sizeof(char *));
    if (out == NULL)
        return NULL;
    size_t idx = 0;
    const char *p = text;
    while (*p != '\0') {
        const char *e = p;
        while (*e != '\0' && *e != '\n')
            e++;
        size_t len = (size_t)(e - p);
        char *line = (char *)malloc(len + 1);
        if (line == NULL) {
            for (size_t i = 0; i < idx; i++)
                free(out[i]);
            free(out);
            return NULL;
        }
        memcpy(line, p, len);
        line[len] = '\0';
        out[idx++] = line;
        if (*e == '\n')
            e++;
        p = e;
    }
    *count = idx;
    return out;
}

static void free_lines(char **lines, size_t count) {
    if (lines == NULL)
        return;
    for (size_t i = 0; i < count; i++)
        free(lines[i]);
    free(lines);
}

int32_t sc_jvm_compile(
    const uint8_t *paths, size_t paths_len,
    const uint8_t *class_dir, size_t class_dir_len,
    const uint8_t *cp, size_t cp_len) {
    if (sc_validate_configured())
        return g_last_rc;
    if (ensure_jvm() != 0)
        return g_last_rc;
    JNIEnv *env = cur_env();
    if (env == NULL)
        return -2;
    (*env)->PushLocalFrame(env, 64);
    char *src_c = slice_cstr(paths, paths_len);
    char *dir_c = slice_cstr(class_dir, class_dir_len);
    char *cp_c = slice_cstr(cp, cp_len);
    if (src_c == NULL || dir_c == NULL || cp_c == NULL) {
        free(src_c); free(dir_c); free(cp_c);
        (*env)->PopLocalFrame(env, NULL);
        return -3;
    }
    size_t nlines = 0;
    char **lines = split_lines(src_c, &nlines);
    free(src_c);
    if (lines == NULL) {
        free(dir_c); free(cp_c);
        (*env)->PopLocalFrame(env, NULL);
        return -3;
    }
    size_t nsrc = 0;
    for (size_t i = 0; i < nlines; i++)
        if (lines[i][0] != '\0')
            nsrc++;
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    if (exc(env) || strCls == NULL) {
        free_lines(lines, nlines); free(dir_c); free(cp_c);
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }
    int has_cp = cp_len > 0 ? 1 : 0;
    int argc = (int)(2 + (has_cp ? 2 : 0) + nsrc);
    jobjectArray jargs = (*env)->NewObjectArray(env, argc, strCls, NULL);
    if (exc(env) || jargs == NULL) {
        free_lines(lines, nlines); free(dir_c); free(cp_c);
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }
    int ai = 0;
    jstring js;
    js = (*env)->NewStringUTF(env, "-d");
    (*env)->SetObjectArrayElement(env, jargs, ai++, js);
    js = (*env)->NewStringUTF(env, dir_c);
    (*env)->SetObjectArrayElement(env, jargs, ai++, js);
    if (has_cp) {
        js = (*env)->NewStringUTF(env, "-cp");
        (*env)->SetObjectArrayElement(env, jargs, ai++, js);
        js = (*env)->NewStringUTF(env, cp_c);
        (*env)->SetObjectArrayElement(env, jargs, ai++, js);
    }
    for (size_t i = 0; i < nlines; i++) {
        if (lines[i][0] == '\0')
            continue;
        js = (*env)->NewStringUTF(env, lines[i]);
        (*env)->SetObjectArrayElement(env, jargs, ai++, js);
    }
    free_lines(lines, nlines);
    free(dir_c);
    free(cp_c);

    jclass tpCls = (*env)->FindClass(env, "javax/tools/ToolProvider");
    if (exc(env) || tpCls == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -5;
    }
    jmethodID midGet = (*env)->GetStaticMethodID(env, tpCls, "getSystemJavaCompiler",
        "()Ljavax/tools/JavaCompiler;");
    if (exc(env) || midGet == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -5;
    }
    jobject compiler = (*env)->CallStaticObjectMethod(env, tpCls, midGet);
    if (exc(env) || compiler == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -6;
    }
    jclass compCls = (*env)->GetObjectClass(env, compiler);
    jmethodID run = (*env)->GetMethodID(env, compCls, "run",
        "(Ljava/io/InputStream;Ljava/io/OutputStream;Ljava/io/OutputStream;[Ljava/lang/String;)I");
    if (exc(env) || run == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -7;
    }
    jint rc = (*env)->CallIntMethod(env, compiler, run, NULL, NULL, NULL, jargs);
    if (exc(env)) {
        (*env)->PopLocalFrame(env, NULL);
        return -8;
    }
    (*env)->PopLocalFrame(env, NULL);
    return rc == 0 ? 0 : -9;
}


static jclass g_mem_compiler_cls = NULL;
static jmethodID g_mem_compiler_mid = NULL;
static char g_mem_compiler_dir[PATH_MAX] = "";
static char g_mem_compiler_classes[PATH_MAX] = "";

static const char *SC_MEM_COMPILER_SOURCE =
    "import java.io.ByteArrayOutputStream;\n"
    "import java.io.IOException;\n"
    "import java.io.OutputStream;\n"
    "import java.net.URI;\n"
    "import java.nio.charset.StandardCharsets;\n"
    "import java.nio.file.Files;\n"
    "import java.nio.file.Path;\n"
    "import java.nio.file.Paths;\n"
    "import java.util.ArrayList;\n"
    "import java.util.Collections;\n"
    "import java.util.HashMap;\n"
    "import java.util.HashSet;\n"
    "import java.util.List;\n"
    "import java.util.Map;\n"
    "import java.util.Set;\n"
    "import javax.tools.DiagnosticCollector;\n"
    "import javax.tools.FileObject;\n"
    "import javax.tools.ForwardingJavaFileManager;\n"
    "import javax.tools.JavaCompiler;\n"
    "import javax.tools.JavaFileObject;\n"
    "import javax.tools.SimpleJavaFileObject;\n"
    "import javax.tools.StandardJavaFileManager;\n"
    "import javax.tools.ToolProvider;\n"
    "\n"
    "public class ScMemCompiler {\n"
    "    static class MemSource extends SimpleJavaFileObject {\n"
    "        final String className;\n"
    "        final String code;\n"
    "        MemSource(String className, String code) {\n"
    "            super(URI.create(\"string:///\" + className.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);\n"
    "            this.className = className;\n"
    "            this.code = code;\n"
    "        }\n"
    "        @Override\n"
    "        public CharSequence getCharContent(boolean ignoreEncodingErrors) {\n"
    "            return code;\n"
    "        }\n"
    "    }\n"
    "\n"
    "    static class MemClass extends SimpleJavaFileObject {\n"
    "        final String className;\n"
    "        final String classDir;\n"
    "        final ByteArrayOutputStream out = new ByteArrayOutputStream();\n"
    "        MemClass(String className, String classDir) {\n"
    "            super(URI.create(\"mem:///\" + className.replace('.', '/') + Kind.CLASS.extension), Kind.CLASS);\n"
    "            this.className = className;\n"
    "            this.classDir = classDir;\n"
    "        }\n"
    "        @Override\n"
    "        public OutputStream openOutputStream() {\n"
    "            return out;\n"
    "        }\n"
    "        void write() throws IOException {\n"
    "            Path p = Paths.get(classDir, className.replace('.', '/') + \".class\");\n"
    "            Path parent = p.getParent();\n"
    "            if (parent != null) {\n"
    "                Files.createDirectories(parent);\n"
    "            }\n"
    "            Files.write(p, out.toByteArray());\n"
    "        }\n"
    "    }\n"
    "\n"
    "    static String packageOf(String className) {\n"
    "        int idx = className.lastIndexOf('.');\n"
    "        return idx >= 0 ? className.substring(0, idx) : \"\";\n"
    "    }\n"
    "\n"
    "    static String simpleNameOfFile(String name) {\n"
    "        int slash = name.lastIndexOf('/');\n"
    "        int back = name.lastIndexOf('\\\\');\n"
    "        int idx = Math.max(slash, back);\n"
    "        String simple = idx >= 0 ? name.substring(idx + 1) : name;\n"
    "        int dot = simple.lastIndexOf('.');\n"
    "        return dot >= 0 ? simple.substring(0, dot) : simple;\n"
    "    }\n"
    "\n"
    "    public static int compile(\n"
    "            String targetName,\n"
    "            String[] names,\n"
    "            String[] sources,\n"
    "            String classDir,\n"
    "            String classPath) {\n"
    "        try {\n"
    "            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();\n"
    "            if (compiler == null) {\n"
    "                return -1;\n"
    "            }\n"
    "            final Map<String, MemSource> inMemory = new HashMap<>();\n"
    "            final Map<String, Set<String>> simpleByPackage = new HashMap<>();\n"
    "            for (int i = 0; i < names.length; i++) {\n"
    "                MemSource src = new MemSource(names[i], sources[i]);\n"
    "                inMemory.put(names[i], src);\n"
    "                String pkg = packageOf(names[i]);\n"
    "                Set<String> simple = simpleByPackage.get(pkg);\n"
    "                if (simple == null) {\n"
    "                    simple = new HashSet<>();\n"
    "                    simpleByPackage.put(pkg, simple);\n"
    "                }\n"
    "                int dot = names[i].lastIndexOf('.');\n"
    "                simple.add(dot >= 0 ? names[i].substring(dot + 1) : names[i]);\n"
    "            }\n"
    "            MemSource target = inMemory.get(targetName);\n"
    "            if (target == null) {\n"
    "                return -2;\n"
    "            }\n"
    "            DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();\n"
    "            final StandardJavaFileManager std = compiler.getStandardFileManager(diags, null, StandardCharsets.UTF_8);\n"
    "            final List<MemClass> outputs = new ArrayList<>();\n"
    "            final String outDir = classDir;\n"
    "            ForwardingJavaFileManager<StandardJavaFileManager> fm = new ForwardingJavaFileManager<StandardJavaFileManager>(std) {\n"
    "                @Override\n"
    "                public String inferBinaryName(Location location, JavaFileObject file) {\n"
    "                    if (file instanceof MemSource) {\n"
    "                        return ((MemSource) file).className;\n"
    "                    }\n"
    "                    if (file instanceof MemClass) {\n"
    "                        return ((MemClass) file).className;\n"
    "                    }\n"
    "                    return super.inferBinaryName(location, file);\n"
    "                }\n"
    "\n"
    "                @Override\n"
    "                public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind, FileObject sibling) throws IOException {\n"
    "                    MemClass mc = new MemClass(className, outDir);\n"
    "                    outputs.add(mc);\n"
    "                    return mc;\n"
    "                }\n"
    "\n"
    "                @Override\n"
    "                public Iterable<JavaFileObject> list(Location location, String packageName, Set<JavaFileObject.Kind> kinds, boolean recurse) throws IOException {\n"
    "                    List<JavaFileObject> result = new ArrayList<>();\n"
    "                    Set<String> inMemSimple = simpleByPackage.get(packageName);\n"
    "                    if (inMemSimple != null) {\n"
    "                        for (MemSource src : inMemory.values()) {\n"
    "                            if (packageOf(src.className).equals(packageName)) {\n"
    "                                result.add(src);\n"
    "                            }\n"
    "                        }\n"
    "                    }\n"
    "                    Iterable<JavaFileObject> stdList = super.list(location, packageName, kinds, recurse);\n"
    "                    if (stdList != null) {\n"
    "                        for (JavaFileObject f : stdList) {\n"
    "                            if (inMemSimple != null && inMemSimple.contains(simpleNameOfFile(f.getName()))) {\n"
    "                                continue;\n"
    "                            }\n"
    "                            result.add(f);\n"
    "                        }\n"
    "                    }\n"
    "                    return result;\n"
    "                }\n"
    "            };\n"
    "            List<String> opts = new ArrayList<>();\n"
    "            opts.add(\"-g:source,lines,vars\");\n"
    "            if (classDir != null && !classDir.isEmpty()) {\n"
    "                Files.createDirectories(Paths.get(classDir));\n"
    "                opts.add(\"-d\");\n"
    "                opts.add(classDir);\n"
    "            }\n"
    "            if (classPath != null && !classPath.isEmpty()) {\n"
    "                opts.add(\"-cp\");\n"
    "                opts.add(classPath);\n"
    "            }\n"
    "            JavaCompiler.CompilationTask task = compiler.getTask(null, fm, diags, opts, null,\n"
    "                    Collections.singletonList(target));\n"
    "            boolean ok = task.call();\n"
    "            std.close();\n"
    "            if (!ok) {\n"
    "                return -3;\n"
    "            }\n"
    "            for (MemClass mc : outputs) {\n"
    "                mc.write();\n"
    "            }\n"
    "            return 0;\n"
    "        } catch (Throwable t) {\n"
    "            return -4;\n"
    "        }\n"
    "    }\n"
    "}\n";

static int sc_write_text_file(const char *path, const char *text) {
    FILE *f = fopen(path, "wb");
    if (f == NULL)
        return -1;
    size_t n = strlen(text);
    int ok = (n == 0 || fwrite(text, 1, n, f) == n);
    fclose(f);
    return ok ? 0 : -1;
}

static int sc_ensure_mem_compiler(JNIEnv *env) {
    if (g_mem_compiler_cls != NULL && g_mem_compiler_mid != NULL)
        return 0;
    const char *tmp = "/tmp/opencode";
    snprintf(g_mem_compiler_dir, sizeof(g_mem_compiler_dir), "%s/blood-sc-memcompiler-%ld",
        tmp, (long)getpid());
    snprintf(g_mem_compiler_classes, sizeof(g_mem_compiler_classes), "%s/classes",
        g_mem_compiler_dir);
    if (mkdir(g_mem_compiler_dir, 0700) != 0 && errno != EEXIST) {
        sc_set_error("failed to create in-memory compiler helper dir");
        return -1;
    }
    if (mkdir(g_mem_compiler_classes, 0700) != 0 && errno != EEXIST) {
        sc_set_error("failed to create in-memory compiler helper classes dir");
        return -1;
    }
    char src_path[PATH_MAX];
    snprintf(src_path, sizeof(src_path), "%s/ScMemCompiler.java", g_mem_compiler_dir);
    if (sc_write_text_file(src_path, SC_MEM_COMPILER_SOURCE) != 0) {
        sc_set_error("failed to write in-memory compiler helper source");
        return -1;
    }
    char cls_path[PATH_MAX];
    snprintf(cls_path, sizeof(cls_path), "%s/ScMemCompiler.class", g_mem_compiler_classes);
    if (access(cls_path, F_OK) != 0) {
        int rc = sc_jvm_compile((const uint8_t *)src_path, strlen(src_path),
            (const uint8_t *)g_mem_compiler_classes, strlen(g_mem_compiler_classes),
            (const uint8_t *)"", 0);
        if (rc != 0) {
            sc_set_error("failed to compile in-memory compiler helper");
            return -1;
        }
    }
    jclass fileCls = (*env)->FindClass(env, "java/io/File");
    jclass uriCls = (*env)->FindClass(env, "java/net/URI");
    jclass urlCls = (*env)->FindClass(env, "java/net/URL");
    jclass clCls = (*env)->FindClass(env, "java/lang/ClassLoader");
    jclass urlclCls = (*env)->FindClass(env, "java/net/URLClassLoader");
    if (exc(env) || fileCls == NULL || uriCls == NULL || urlCls == NULL || clCls == NULL
        || urlclCls == NULL) {
        sc_set_error("failed to resolve URLClassLoader helpers");
        return -1;
    }
    jmethodID fileCtor = (*env)->GetMethodID(env, fileCls, "<init>", "(Ljava/lang/String;)V");
    jmethodID toURI = (*env)->GetMethodID(env, fileCls, "toURI", "()Ljava/net/URI;");
    jmethodID toURL = (*env)->GetMethodID(env, uriCls, "toURL", "()Ljava/net/URL;");
    jmethodID getSysCL = (*env)->GetStaticMethodID(env, clCls, "getSystemClassLoader",
        "()Ljava/lang/ClassLoader;");
    jmethodID urlclCtor = (*env)->GetMethodID(env, urlclCls, "<init>",
        "([Ljava/net/URL;Ljava/lang/ClassLoader;)V");
    if (exc(env) || fileCtor == NULL || toURI == NULL || toURL == NULL || getSysCL == NULL
        || urlclCtor == NULL) {
        sc_set_error("failed to resolve URLClassLoader methods");
        return -1;
    }
    jobjectArray urls = (*env)->NewObjectArray(env, 1, urlCls, NULL);
    jstring jdir = (*env)->NewStringUTF(env, g_mem_compiler_classes);
    jobject fobj = (*env)->NewObject(env, fileCls, fileCtor, jdir);
    jobject uobj = (*env)->CallObjectMethod(env, fobj, toURI);
    jobject urlobj = (*env)->CallObjectMethod(env, uobj, toURL);
    (*env)->SetObjectArrayElement(env, urls, 0, urlobj);
    jobject parent = (*env)->CallStaticObjectMethod(env, clCls, getSysCL);
    jobject loader = (*env)->NewObject(env, urlclCls, urlclCtor, urls, parent);
    if (exc(env) || loader == NULL) {
        sc_set_error("failed to create in-memory compiler helper loader");
        return -1;
    }
    jmethodID loadClass = (*env)->GetMethodID(env, clCls, "loadClass",
        "(Ljava/lang/String;)Ljava/lang/Class;");
    if (exc(env) || loadClass == NULL) {
        sc_set_error("failed to resolve ClassLoader.loadClass");
        return -1;
    }
    jstring jname = (*env)->NewStringUTF(env, "ScMemCompiler");
    jobject clazz = (*env)->CallObjectMethod(env, loader, loadClass, jname);
    if (exc(env) || clazz == NULL) {
        sc_set_error("failed to load in-memory compiler helper class");
        return -1;
    }
    g_mem_compiler_cls = (jclass)(*env)->NewGlobalRef(env, clazz);
    g_mem_compiler_mid = (*env)->GetStaticMethodID(env, g_mem_compiler_cls, "compile",
        "(Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I");
    if (exc(env) || g_mem_compiler_mid == NULL) {
        g_mem_compiler_cls = NULL;
        sc_set_error("failed to resolve ScMemCompiler.compile");
        return -1;
    }
    return 0;
}

static jstring sc_jstr_len(JNIEnv *env, const uint8_t *p, size_t n) {
    char *s = slice_cstr(p, n);
    if (s == NULL)
        return NULL;
    jstring js = (*env)->NewStringUTF(env, s);
    free(s);
    return js;
}

int32_t sc_jvm_compile_sources(
    const uint8_t *blob, size_t blob_len,
    const uint8_t *class_dir, size_t class_dir_len,
    const uint8_t *cp, size_t cp_len) {
    if (sc_validate_configured())
        return g_last_rc;
    if (ensure_jvm() != 0)
        return g_last_rc;
    JNIEnv *env = cur_env();
    if (env == NULL)
        return -2;
    (*env)->PushLocalFrame(env, 128);
    if (sc_ensure_mem_compiler(env) != 0) {
        (*env)->PopLocalFrame(env, NULL);
        return -20;
    }
    /* Blob format: target-name NUL, then repeated (name NUL source NUL). */
    size_t pos = 0;
    size_t target_end = 0;
    while (target_end < blob_len && blob[target_end] != 0)
        target_end++;
    if (target_end >= blob_len) {
        (*env)->PopLocalFrame(env, NULL);
        return -3;
    }
    pos = target_end + 1;
    size_t scan = pos;
    size_t nsrc = 0;
    while (scan < blob_len) {
        while (scan < blob_len && blob[scan] != 0)
            scan++;
        if (scan >= blob_len) {
            (*env)->PopLocalFrame(env, NULL);
            return -3;
        }
        scan++;
        while (scan < blob_len && blob[scan] != 0)
            scan++;
        if (scan >= blob_len) {
            (*env)->PopLocalFrame(env, NULL);
            return -3;
        }
        scan++;
        nsrc++;
    }
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    if (exc(env) || strCls == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }
    jobjectArray names = (*env)->NewObjectArray(env, (jsize)nsrc, strCls, NULL);
    jobjectArray sources = (*env)->NewObjectArray(env, (jsize)nsrc, strCls, NULL);
    if (exc(env) || names == NULL || sources == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }
    size_t idx = 0;
    scan = pos;
    while (scan < blob_len) {
        size_t name_end = scan;
        while (name_end < blob_len && blob[name_end] != 0)
            name_end++;
        jstring jn = sc_jstr_len(env, blob + scan, name_end - scan);
        scan = name_end + 1;
        size_t src_end = scan;
        while (src_end < blob_len && blob[src_end] != 0)
            src_end++;
        jstring js = sc_jstr_len(env, blob + scan, src_end - scan);
        scan = src_end + 1;
        if (jn == NULL || js == NULL || exc(env)) {
            (*env)->PopLocalFrame(env, NULL);
            return -5;
        }
        (*env)->SetObjectArrayElement(env, names, (jsize)idx, jn);
        (*env)->SetObjectArrayElement(env, sources, (jsize)idx, js);
        idx++;
    }
    jstring jtarget = sc_jstr_len(env, blob, target_end);
    jstring jdir = sc_jstr_len(env, class_dir, class_dir_len);
    jstring jcp = sc_jstr_len(env, cp, cp_len);
    if (jtarget == NULL || jdir == NULL || jcp == NULL || exc(env)) {
        (*env)->PopLocalFrame(env, NULL);
        return -5;
    }
    jint rc = (*env)->CallStaticIntMethod(env, g_mem_compiler_cls, g_mem_compiler_mid,
        jtarget, names, sources, jdir, jcp);
    int had_exc = exc(env);
    (*env)->PopLocalFrame(env, NULL);
    if (had_exc)
        return -8;
    return rc == 0 ? 0 : rc;
}


static int sc_member_accessible(JNIEnv *env, jobject member, jclass memberCls, const char *context) {
    if (memberCls == NULL || exc(env))
        return -1;
    jmethodID getMods = (*env)->GetMethodID(env, memberCls, "getModifiers", "()I");
    if (exc(env) || getMods == NULL)
        return -1;
    jint mods = (*env)->CallIntMethod(env, member, getMods);
    if (exc(env))
        return -1;
    /* Public members are invocable without an accessibility override; only
     * non-public members need setAccessible. Failing to override a non-public
     * member is reported instead of being silently ignored. */
    if ((mods & 0x0001) != 0)
        return 0;
    jclass accCls = (*env)->FindClass(env, "java/lang/reflect/AccessibleObject");
    if (exc(env) || accCls == NULL)
        return -1;
    jmethodID setAcc = (*env)->GetMethodID(env, accCls, "setAccessible", "(Z)V");
    if (exc(env) || setAcc == NULL)
        return -1;
    (*env)->CallVoidMethod(env, member, setAcc, JNI_TRUE);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        sc_set_error(context);
        return -1;
    }
    return 0;
}

static int sc_url_append(uint8_t *out, size_t out_len, size_t *pos, const char *s) {
    size_t n = (s != NULL) ? strlen(s) : 0;
    if (*pos + n + 1 > out_len)
        return -1;
    if (n > 0)
        memcpy(out + *pos, s, n);
    *pos += n;
    out[(*pos)++] = 0;
    return 0;
}

static int sc_url_append_jstr(JNIEnv *env, uint8_t *out, size_t out_len, size_t *pos, jstring js) {
    if (js == NULL)
        return sc_url_append(out, out_len, pos, "");
    const char *utf = (*env)->GetStringUTFChars(env, js, NULL);
    if (utf == NULL) {
        exc(env);
        return -1;
    }
    int rc = sc_url_append(out, out_len, pos, utf);
    (*env)->ReleaseStringUTFChars(env, js, utf);
    return rc;
}


#define SC_URL_CACHE_MAX 256
static char *g_url_cache_keys[SC_URL_CACHE_MAX];
static jobject g_url_cache_refs[SC_URL_CACHE_MAX];
static int g_url_cache_count = 0;

static int sc_url_cache_slot(JNIEnv *env, jobject url, const char *key) {
    for (int i = 0; i < g_url_cache_count; i++) {
        if (g_url_cache_keys[i] != NULL && strcmp(g_url_cache_keys[i], key) == 0)
            return i + 1;
    }
    if (g_url_cache_count >= SC_URL_CACHE_MAX)
        return -1;
    jobject gref = (*env)->NewGlobalRef(env, url);
    if (gref == NULL || exc(env)) {
        exc(env);
        return -2;
    }
    char *copy = strdup(key);
    if (copy == NULL) {
        (*env)->DeleteGlobalRef(env, gref);
        return -3;
    }
    int idx = g_url_cache_count++;
    g_url_cache_keys[idx] = copy;
    g_url_cache_refs[idx] = gref;
    return idx + 1;
}

int32_t sc_jvm_url_parse(
    const uint8_t *text, size_t text_len,
    uint8_t *out_buf, size_t out_len) {
    if (sc_validate_configured())
        return g_last_rc;
    if (ensure_jvm() != 0)
        return g_last_rc;
    JNIEnv *env = cur_env();
    if (env == NULL)
        return -2;
    (*env)->PushLocalFrame(env, 96);
    jclass urlCls = (*env)->FindClass(env, "java/net/URL");
    if (exc(env) || urlCls == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -3;
    }
    jmethodID ctor = (*env)->GetMethodID(env, urlCls, "<init>", "(Ljava/lang/String;)V");
    jmethodID getProtocol = (*env)->GetMethodID(env, urlCls, "getProtocol", "()Ljava/lang/String;");
    jmethodID getHost = (*env)->GetMethodID(env, urlCls, "getHost", "()Ljava/lang/String;");
    jmethodID getPort = (*env)->GetMethodID(env, urlCls, "getPort", "()I");
    jmethodID getFile = (*env)->GetMethodID(env, urlCls, "getFile", "()Ljava/lang/String;");
    jmethodID getPath = (*env)->GetMethodID(env, urlCls, "getPath", "()Ljava/lang/String;");
    jmethodID getQuery = (*env)->GetMethodID(env, urlCls, "getQuery", "()Ljava/lang/String;");
    jmethodID getRef = (*env)->GetMethodID(env, urlCls, "getRef", "()Ljava/lang/String;");
    jmethodID toExternalForm = (*env)->GetMethodID(env, urlCls, "toExternalForm", "()Ljava/lang/String;");
    if (exc(env) || ctor == NULL || getProtocol == NULL || getHost == NULL || getPort == NULL
        || getFile == NULL || getPath == NULL || getQuery == NULL || getRef == NULL
        || toExternalForm == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }
    jstring jinput = sc_jstr_len(env, text, text_len);
    if (jinput == NULL || exc(env)) {
        (*env)->PopLocalFrame(env, NULL);
        return -5;
    }
    jobject url = (*env)->NewObject(env, urlCls, ctor, jinput);
    if (exc(env) || url == NULL) {
        (*env)->ExceptionClear(env);
        sc_set_error("invalid URL");
        (*env)->PopLocalFrame(env, NULL);
        return -6;
    }
    jstring ext_js = (jstring)(*env)->CallObjectMethod(env, url, toExternalForm);
    if (exc(env) || ext_js == NULL) {
        exc(env);
        (*env)->PopLocalFrame(env, NULL);
        return -9;
    }
    const char *ext_utf = (*env)->GetStringUTFChars(env, ext_js, NULL);
    if (ext_utf == NULL) {
        exc(env);
        (*env)->PopLocalFrame(env, NULL);
        return -9;
    }
    int slot = sc_url_cache_slot(env, url, ext_utf);
    (*env)->ReleaseStringUTFChars(env, ext_js, ext_utf);
    if (slot <= 0) {
        (*env)->PopLocalFrame(env, NULL);
        return -10;
    }
    if (out_len < 8) {
        (*env)->PopLocalFrame(env, NULL);
        return -10;
    }
    uint64_t hval = (uint64_t)slot;
    for (int hi = 0; hi < 8; hi++)
        out_buf[hi] = (uint8_t)((hval >> (8 * hi)) & 0xffu);
    size_t pos = 8;
    int rc = 0;
    rc = sc_url_append_jstr(env, out_buf, out_len, &pos,
        (jstring)(*env)->CallObjectMethod(env, url, getProtocol));
    if (rc == 0 && !exc(env))
        rc = sc_url_append_jstr(env, out_buf, out_len, &pos,
            (jstring)(*env)->CallObjectMethod(env, url, getHost));
    if (rc == 0 && !exc(env)) {
        jint port = (*env)->CallIntMethod(env, url, getPort);
        char port_text[32];
        snprintf(port_text, sizeof(port_text), "%d", (int)port);
        rc = sc_url_append(out_buf, out_len, &pos, port_text);
    }
    if (rc == 0 && !exc(env))
        rc = sc_url_append_jstr(env, out_buf, out_len, &pos,
            (jstring)(*env)->CallObjectMethod(env, url, getFile));
    if (rc == 0 && !exc(env))
        rc = sc_url_append_jstr(env, out_buf, out_len, &pos,
            (jstring)(*env)->CallObjectMethod(env, url, getPath));
    if (rc == 0 && !exc(env))
        rc = sc_url_append_jstr(env, out_buf, out_len, &pos,
            (jstring)(*env)->CallObjectMethod(env, url, getQuery));
    if (rc == 0 && !exc(env))
        rc = sc_url_append_jstr(env, out_buf, out_len, &pos,
            (jstring)(*env)->CallObjectMethod(env, url, getRef));
    if (rc == 0 && !exc(env))
        rc = sc_url_append_jstr(env, out_buf, out_len, &pos,
            (jstring)(*env)->CallObjectMethod(env, url, toExternalForm));
    int had_exc = exc(env);
    (*env)->PopLocalFrame(env, NULL);
    if (had_exc)
        return -7;
    if (rc != 0 || pos <= 8)
        return -8;
    return (int32_t)pos;
}

int32_t sc_jvm_url_live_external_form(
    int64_t handle, uint8_t *out_buf, size_t out_len) {
    if (handle == 0)
        return -1;
    if (sc_validate_configured())
        return g_last_rc;
    if (ensure_jvm() != 0)
        return g_last_rc;
    JNIEnv *env = cur_env();
    if (env == NULL)
        return -2;
    (*env)->PushLocalFrame(env, 32);
    jclass urlCls = (*env)->FindClass(env, "java/net/URL");
    if (exc(env) || urlCls == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -3;
    }
    jmethodID toExternalForm = (*env)->GetMethodID(env, urlCls, "toExternalForm",
        "()Ljava/lang/String;");
    if (exc(env) || toExternalForm == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }
    if (handle < 1 || handle > (int64_t)g_url_cache_count) {
        (*env)->PopLocalFrame(env, NULL);
        return -1;
    }
    jobject url = g_url_cache_refs[(int)(handle - 1)];
    jstring js = (jstring)(*env)->CallObjectMethod(env, url, toExternalForm);
    if (exc(env) || js == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -5;
    }
    const char *utf = (*env)->GetStringUTFChars(env, js, NULL);
    if (utf == NULL) {
        exc(env);
        (*env)->PopLocalFrame(env, NULL);
        return -6;
    }
    size_t n = strlen(utf);
    if (n > out_len) {
        (*env)->ReleaseStringUTFChars(env, js, utf);
        (*env)->PopLocalFrame(env, NULL);
        return -7;
    }
    if (n > 0)
        memcpy(out_buf, utf, n);
    (*env)->ReleaseStringUTFChars(env, js, utf);
    (*env)->PopLocalFrame(env, NULL);
    return (int32_t)n;
}

int32_t sc_jvm_invoke(
    const uint8_t *cp, size_t cp_len,
    const uint8_t *cls_name, size_t cls_name_len,
    const uint8_t *method_name, size_t method_name_len,
    uint8_t *out_buf, size_t out_len) {
    if (sc_validate_configured())
        return g_last_rc;
    if (ensure_jvm() != 0)
        return g_last_rc;
    JNIEnv *env = cur_env();
    if (env == NULL)
        return -2;
    (*env)->PushLocalFrame(env, 96);
    char *cp_c = slice_cstr(cp, cp_len);
    if (cp_c == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -3;
    }

    jclass fileCls = (*env)->FindClass(env, "java/io/File");
    jclass uriCls = (*env)->FindClass(env, "java/net/URI");
    jclass urlCls = (*env)->FindClass(env, "java/net/URL");
    jclass clCls = (*env)->FindClass(env, "java/lang/ClassLoader");
    if (exc(env) || fileCls == NULL || uriCls == NULL || urlCls == NULL || clCls == NULL) {
        free(cp_c);
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }
    jmethodID fileCtor = (*env)->GetMethodID(env, fileCls, "<init>", "(Ljava/lang/String;)V");
    jmethodID toURI = (*env)->GetMethodID(env, fileCls, "toURI", "()Ljava/net/URI;");
    jmethodID toURL = (*env)->GetMethodID(env, uriCls, "toURL", "()Ljava/net/URL;");
    jmethodID getSysCL = (*env)->GetStaticMethodID(env, clCls, "getSystemClassLoader",
        "()Ljava/lang/ClassLoader;");
    if (exc(env) || fileCtor == NULL || toURI == NULL || toURL == NULL || getSysCL == NULL) {
        free(cp_c);
        (*env)->PopLocalFrame(env, NULL);
        return -4;
    }

    size_t nurls = 1;
    for (size_t i = 0; cp_c[i] != '\0'; i++)
        if (cp_c[i] == ':')
            nurls++;
    jobjectArray urls = (*env)->NewObjectArray(env, (jsize)nurls, urlCls, NULL);
    size_t ui = 0;
    char *p = cp_c;
    while (ui < nurls) {
        char *e = p;
        while (*e != '\0' && *e != ':')
            e++;
        size_t len = (size_t)(e - p);
        char *entry = (char *)malloc(len + 1);
        memcpy(entry, p, len);
        entry[len] = '\0';
        jstring jentry = (*env)->NewStringUTF(env, entry);
        free(entry);
        jobject fobj = (*env)->NewObject(env, fileCls, fileCtor, jentry);
        jobject uobj = (*env)->CallObjectMethod(env, fobj, toURI);
        jobject urlobj = (*env)->CallObjectMethod(env, uobj, toURL);
        if (ui < nurls)
            (*env)->SetObjectArrayElement(env, urls, (jsize)ui, urlobj);
        ui++;
        if (*e == ':')
            p = e + 1;
        else
            break;
    }
    free(cp_c);
    if (exc(env)) {
        (*env)->PopLocalFrame(env, NULL);
        return -5;
    }
    jclass urlclCls = (*env)->FindClass(env, "java/net/URLClassLoader");
    jmethodID urlclCtor = (*env)->GetMethodID(env, urlclCls, "<init>",
        "([Ljava/net/URL;Ljava/lang/ClassLoader;)V");
    jobject parent = (*env)->CallStaticObjectMethod(env, clCls, getSysCL);
    jobject loader = (*env)->NewObject(env, urlclCls, urlclCtor, urls, parent);
    if (exc(env) || loader == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -6;
    }

    jstring jcls;
    jstring jmethod;
    if (jstr(env, cls_name, cls_name_len, &jcls) != 0) {
        exc(env);
        (*env)->PopLocalFrame(env, NULL);
        return -7;
    }
    if (jstr(env, method_name, method_name_len, &jmethod) != 0 || exc(env)) {
        (*env)->PopLocalFrame(env, NULL);
        return -7;
    }
    jmethodID loadClass = (*env)->GetMethodID(env, clCls, "loadClass",
        "(Ljava/lang/String;)Ljava/lang/Class;");
    jobject clazz = (*env)->CallObjectMethod(env, loader, loadClass, jcls);
    if (exc(env) || clazz == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -8;
    }

    jclass classMeta = (*env)->FindClass(env, "java/lang/Class");
    jclass objCls = (*env)->FindClass(env, "java/lang/Object");
    if (exc(env) || classMeta == NULL || objCls == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -9;
    }
    jobjectArray emptyClasses = (*env)->NewObjectArray(env, 0, classMeta, NULL);
    jobjectArray emptyObjects = (*env)->NewObjectArray(env, 0, objCls, NULL);
    jmethodID getDeclaredCtor = (*env)->GetMethodID(env, classMeta, "getDeclaredConstructor",
        "([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;");
    jobject ctor = (*env)->CallObjectMethod(env, clazz, getDeclaredCtor, emptyClasses);
    if (exc(env) || ctor == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -10;
    }
    jclass ctorCls = (*env)->FindClass(env, "java/lang/reflect/Constructor");
    jmethodID ctorNew = (*env)->GetMethodID(env, ctorCls, "newInstance",
        "([Ljava/lang/Object;)Ljava/lang/Object;");
    if (exc(env) || ctorNew == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -11;
    }
    if (sc_member_accessible(env, ctor, ctorCls, "non-public constructor accessibility override failed") != 0) {
        (*env)->PopLocalFrame(env, NULL);
        return -17;
    }
    jobject obj = (*env)->CallObjectMethod(env, ctor, ctorNew, emptyObjects);
    if (exc(env) || obj == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -12;
    }

    jmethodID getDeclaredMethod = (*env)->GetMethodID(env, classMeta, "getDeclaredMethod",
        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;");
    jobject method = (*env)->CallObjectMethod(env, clazz, getDeclaredMethod, jmethod, emptyClasses);
    if (exc(env) || method == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -13;
    }
    jclass methodCls = (*env)->FindClass(env, "java/lang/reflect/Method");
    if (exc(env) || methodCls == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -13;
    }
    if (sc_member_accessible(env, method, methodCls, "non-public method accessibility override failed") != 0) {
        (*env)->PopLocalFrame(env, NULL);
        return -18;
    }

    // Capture System.out around the invocation.
    jclass sysCls = (*env)->FindClass(env, "java/lang/System");
    jclass baosCls = (*env)->FindClass(env, "java/io/ByteArrayOutputStream");
    jclass psCls = (*env)->FindClass(env, "java/io/PrintStream");
    if (exc(env) || sysCls == NULL || baosCls == NULL || psCls == NULL) {
        sc_set_error("failed to resolve System/PrintStream/ByteArrayOutputStream");
        (*env)->PopLocalFrame(env, NULL);
        return -14;
    }
    jmethodID baosCtor = (*env)->GetMethodID(env, baosCls, "<init>", "()V");
    jobject baos = (*env)->NewObject(env, baosCls, baosCtor);
    jmethodID psCtor = (*env)->GetMethodID(env, psCls, "<init>", "(Ljava/io/OutputStream;)V");
    jobject ps = (*env)->NewObject(env, psCls, psCtor, baos);
    jfieldID outField = (*env)->GetStaticFieldID(env, sysCls, "out", "Ljava/io/PrintStream;");
    jobject oldOut = (*env)->GetStaticObjectField(env, sysCls, outField);
    jmethodID setOut = (*env)->GetStaticMethodID(env, sysCls, "setOut",
        "(Ljava/io/PrintStream;)V");
    (*env)->CallStaticVoidMethod(env, sysCls, setOut, ps);

    jmethodID invokeMid = (*env)->GetMethodID(env, methodCls, "invoke",
        "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;");
    jobject result = (*env)->CallObjectMethod(env, method, invokeMid, obj, emptyObjects);
    int had_exc = exc(env);
    if (!had_exc && result != NULL) {
        jclass strCls = (*env)->FindClass(env, "java/lang/String");
        jmethodID valueOf = (*env)->GetStaticMethodID(env, strCls, "valueOf",
            "(Ljava/lang/Object;)Ljava/lang/String;");
        jstring rs = (*env)->CallStaticObjectMethod(env, strCls, valueOf, result);
        if (!exc(env)) {
            jmethodID print = (*env)->GetMethodID(env, psCls, "print", "(Ljava/lang/String;)V");
            (*env)->CallVoidMethod(env, ps, print, rs);
        }
    }
    (*env)->CallStaticVoidMethod(env, sysCls, setOut, oldOut);
    jmethodID flush = (*env)->GetMethodID(env, psCls, "flush", "()V");
    if (flush != NULL)
        (*env)->CallVoidMethod(env, ps, flush);
    if (had_exc || exc(env)) {
        (*env)->PopLocalFrame(env, NULL);
        return -15;
    }
    jmethodID toStringUtf8 = (*env)->GetMethodID(env, baosCls, "toString",
        "(Ljava/lang/String;)Ljava/lang/String;");
    jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
    jstring captured = (*env)->CallObjectMethod(env, baos, toStringUtf8, utf8);
    if (exc(env) || captured == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -16;
    }
    const char *utf = (*env)->GetStringUTFChars(env, captured, NULL);
    if (utf == NULL) {
        (*env)->PopLocalFrame(env, NULL);
        return -17;
    }
    size_t n = strlen(utf);
    size_t copy = n;
    if (copy > out_len)
        copy = out_len;
    if (copy > 0)
        memcpy(out_buf, utf, copy);
    (*env)->ReleaseStringUTFChars(env, captured, utf);
    (*env)->PopLocalFrame(env, NULL);
    return (int32_t)copy;
}
