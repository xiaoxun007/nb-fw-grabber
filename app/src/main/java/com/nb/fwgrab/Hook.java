package com.nb.fwgrab;

import android.os.Environment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 九号固件抓取模块 v3
 *
 * v2 的问题：直接用 XposedHelpers.findClass("okhttp3.Request", lp.classLoader)。
 *   九号 2026-12 之后的版本把 classes.dex 做成了「小壳 dex + 大载荷」结构
 *   （头部 map 只声明 30 个类 / 4895 条字符串，尾部还有 120MB 载荷），
 *   okhttp 相关类由子 ClassLoader 在运行时加载，父加载器按名字查不到，
 *   于是每个进程一启动就 ClassNotFoundException，hook 从来没装上。
 *
 * v3 的做法：不按名字找类，改成「类一被加载就挂」。
 *   1) hook java.lang.ClassLoader.loadClass(String)
 *        只要返回的 Class 名字是 okhttp3.Request / Request$Builder，
 *        立刻给它的 url() 挂旁观 hook（幂等，装过就不再装）
 *   2) hook java.net.URL 的构造器做兜底（有些 SDK 直接拼 URL 对象）
 *   全程只读，不拦截、不修改任何调用链，不阻塞业务线程。
 */
public class Hook implements IXposedHookLoadPackage {

    private static final String PKG = "cn.ninebot.ninebot";
    private static final String TAG = "NBfirmware";

    /** 命中任意一条就认为是固件直链 */
    private static final String[] NEEDLES = {
            "/blueEncrypt/",
            "blueEncrypt",
            "ota-bj.ninebot.com",
    };

    private static File outDir;
    private static ExecutorService pool;

    private static volatile boolean hookedReq = false;
    private static volatile boolean hookedBuilder = false;
    private static volatile boolean sawOkhttp = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) {
            return;
        }
        outDir = new File(Environment.getExternalStorageDirectory(),
                "Android/data/" + PKG + "/files/fw");
        if (!outDir.exists()) {
            outDir.mkdirs();
        }
        logLine("v3 loaded; out=" + outDir.getAbsolutePath() + "; proc=" + lp.processName);

        pool = Executors.newSingleThreadExecutor();

        hookClassLoader();
        hookJavaUrl();
        logLine("v3 ready (waiting for okhttp3 classes to load)");
    }

    /** 核心：只要 okhttp3.Request / Request$Builder 被任何 ClassLoader 加载，就挂上去 */
    private void hookClassLoader() {
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (hookedReq && hookedBuilder) {
                            return;
                        }
                        Object a0 = p.args != null && p.args.length > 0 ? p.args[0] : null;
                        if (!(a0 instanceof String)) {
                            return;
                        }
                        String name = (String) a0;
                        if (!name.startsWith("okhttp3.")) {
                            return;
                        }
                        if (!sawOkhttp) {
                            sawOkhttp = true;
                            logLine("see " + name + " loaded");
                        }
                        Object r = p.getResult();
                        if (!(r instanceof Class)) {
                            return;
                        }
                        Class<?> c = (Class<?>) r;
                        if ("okhttp3.Request".equals(name)) {
                            hookRequest(c);
                        } else if ("okhttp3.Request$Builder".equals(name)) {
                            hookBuilder(c);
                        }
                    } catch (Throwable t) {
                        logLine("loadClass hook err: " + t);
                    }
                }
            });
            logLine("hooked ClassLoader.loadClass");
        } catch (Throwable t) {
            logLine("hook loadClass failed: " + t);
        }
    }

    private void hookRequest(Class<?> cls) {
        if (hookedReq) {
            return;
        }
        hookedReq = true;
        try {
            XposedHelpers.findAndHookMethod(cls, "url", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object u = p.getResult();
                        if (u != null) {
                            check(u.toString());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            logLine("hooked Request.url() [" + cls.getClassLoader() + "]");
        } catch (Throwable t) {
            logLine("hook Request.url failed: " + t);
        }
    }

    private void hookBuilder(Class<?> cls) {
        if (hookedBuilder) {
            return;
        }
        hookedBuilder = true;
        try {
            XposedHelpers.findAndHookMethod(cls, "url", String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object a = p.args[0];
                        if (a != null) {
                            check(a.toString());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            logLine("hooked Request$Builder.url(String)");
        } catch (Throwable t) {
            logLine("hook Builder.url(String) failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(cls, "url", URL.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object a = p.args[0];
                        if (a != null) {
                            check(a.toString());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            logLine("hooked Request$Builder.url(URL)");
        } catch (Throwable ignored) {
        }
    }

    /** 兜底：直接 new URL("...") 的路径 */
    private void hookJavaUrl() {
        try {
            XposedHelpers.findAndHookConstructor(URL.class, String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object a = p.args[0];
                        if (a instanceof String) {
                            check((String) a);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            logLine("hooked java.net.URL");
        } catch (Throwable t) {
            logLine("hook java.net.URL failed: " + t);
        }
    }

    private static void check(String url) {
        if (url == null || url.length() < 16) {
            return;
        }
        for (String n : NEEDLES) {
            if (url.contains(n)) {
                onUrl(url);
                return;
            }
        }
    }

    private static void onUrl(final String url) {
        if (pool == null) {
            return;
        }
        try {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        download(url);
                    } catch (Throwable t) {
                        logLine("download err: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            logLine("enqueue err: " + t);
        }
    }

    private static void download(String url) {
        String name = nameOf(url);
        File dst = new File(outDir, name);
        if (dst.exists() && dst.length() > 1024) {
            logLine("have " + name + " (" + dst.length() + "B)");
            return;
        }
        logLine("GET " + name);

        File tmp = new File(outDir, name + ".part");
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestProperty("User-Agent", "okhttp/4.9.1");
            c.setConnectTimeout(20000);
            c.setReadTimeout(180000);
            c.setInstanceFollowRedirects(true);

            int code = c.getResponseCode();
            if (code != 200) {
                logLine("http " + code + " " + name);
                return;
            }

            long expect = -1;
            String clen = c.getHeaderField("Content-Length");
            if (clen != null) {
                try {
                    expect = Long.parseLong(clen);
                } catch (NumberFormatException ignored) {
                }
            }

            InputStream in = c.getInputStream();
            FileOutputStream fos = new FileOutputStream(tmp);
            byte[] buf = new byte[65536];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                total += n;
            }
            fos.flush();
            fos.close();
            in.close();

            if (expect > 0 && total != expect) {
                logLine("len mismatch " + total + "/" + expect);
                tmp.delete();
                return;
            }
            if (tmp.renameTo(dst)) {
                logLine("saved " + name + " " + total + "B");
                manifest(name, total, url);
            } else {
                logLine("rename failed " + name);
            }
        } catch (Throwable t) {
            logLine("dl fail " + name + ": " + t);
            tmp.delete();
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static String nameOf(String url) {
        try {
            String path = new URL(url).getPath();
            String[] seg = path.split("/");
            String file = seg[seg.length - 1];
            if (file.isEmpty()) {
                file = "firmware.bin";
            }
            String part = seg.length >= 4 ? seg[2] : "FW";
            return part + "_" + file;
        } catch (Throwable t) {
            return "firmware.bin";
        }
    }

    private static void manifest(String name, long size, String url) {
        try {
            FileWriter w = new FileWriter(new File(outDir, "manifest.txt"), true);
            w.write(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                    + "  " + name + "  " + size + " bytes\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }

    private static void logLine(String s) {
        XposedBridge.log(TAG + ": " + s);
        if (outDir == null) {
            return;
        }
        try {
            FileWriter w = new FileWriter(new File(outDir, "hook.log"), true);
            w.write(new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date())
                    + " " + s + "\n");
            w.close();
        } catch (Throwable ignored) {
        }
    }
}
