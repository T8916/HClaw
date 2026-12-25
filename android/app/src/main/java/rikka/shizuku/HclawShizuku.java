package rikka.shizuku;

import moe.shizuku.server.IShizukuService;

/**
 * 氢Claw 的 Shizuku 提权辅助类.
 *
 * 放在 rikka.shizuku 包下是为了能访问包级私有的 ShizukuRemoteProcess 构造器与
 * protected 的 Shizuku.requireService(); 只做一件事: 通过 Shizuku 服务起一个子进程.
 * 仅当用户在 App 内显式开启专家模式且 Shizuku 已授权后才会被调用.
 */
public final class HclawShizuku {
    private HclawShizuku() {
    }

    public static ShizukuRemoteProcess newProcess(String[] cmd) throws Exception {
        if (!Shizuku.pingBinder()) {
            throw new IllegalStateException("Shizuku 服务未运行");
        }
        IShizukuService service = Shizuku.requireService();
        if (service == null) {
            throw new IllegalStateException("Shizuku 服务未连接");
        }
        return new ShizukuRemoteProcess(service.newProcess(cmd, null, null));
    }
}
