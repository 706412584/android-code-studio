/*
 * This file is part of AndroidCodeStudio.
 *
 * Ported from LineCode Pro (https://github.com/LangLang03/LineCodePro),
 * licensed under the GNU General Public License v3.0 or later.
 * Modifications for AndroidCodeStudio are licensed under the same terms.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ai.protocol;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Locale;

/**
 * 全局出网代理持有者。
 *
 * <p>HTTP 出口（SimpleHttpClient、模型协议）在 openConnection 时经 {@link #proxyFor(String)}
 * 获取显式 Proxy；localhost/127.0.0.1/10.0.2.2 永远直连，避免本地服务被代理自锁。</p>
 */
public final class AppProxy {

    private static volatile String host = "";
    private static volatile int port = 0;

    private AppProxy() {
    }

    /** 应用（或清除）代理。host 为空/端口非法时清除。 */
    public static void apply(String proxyHost, int proxyPort) {
        if (proxyHost == null || proxyHost.trim().isEmpty() || proxyPort <= 0 || proxyPort > 65535) {
            host = "";
            port = 0;
            return;
        }
        host = proxyHost.trim();
        port = proxyPort;
    }

    public static boolean isEnabled() {
        return host.length() > 0 && port > 0;
    }

    public static String host() {
        return host;
    }

    public static int port() {
        return port;
    }

    /** 代理 URL（http://host:port）；未启用返回空串。 */
    public static String proxyUrl() {
        return isEnabled() ? "http://" + host + ":" + port : "";
    }

    /**
     * 按 URL host 决定连接用 Proxy：目标为本地回环时 {@link Proxy#NO_PROXY}，
     * 显式代理（{@link #apply}，测试/内部链路）优先，未启用时**退回系统代理**
     * （{@code ProxySelector.getDefault()}，即用户在 WiFi 设置里配的代理）。
     *
     * <p><b>为什么要退回系统代理而不是 NO_PROXY</b>：GitHub 在部分网络下 443 直连
     * 被阻断（实测 2026-12：设备直连超时，用户配了 WiFi 代理的浏览器能打开 GitHub，
     * 而云编译的 Device Flow 请求永远失败——用户看到的就是「登录坏了」）。HTTP
     * 出口与 WebView/浏览器保持同一代理语义，用户怎么配网络，App 内所有出网就怎么走。
     */
    public static Proxy proxyFor(String urlHost) {
        if (isLocalHost(urlHost)) {
            return Proxy.NO_PROXY;
        }
        if (isEnabled()) {
            return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port));
        }
        return systemProxyFor(urlHost);
    }

    /** 系统代理解析；取不到或异常时直连。 */
    private static Proxy systemProxyFor(String urlHost) {
        try {
            java.net.ProxySelector selector = java.net.ProxySelector.getDefault();
            if (selector == null) {
                return Proxy.NO_PROXY;
            }
            String host = urlHost == null ? "" : urlHost;
            java.util.List<Proxy> proxies =
                    selector.select(new java.net.URI("https://" + host + "/"));
            if (proxies != null) {
                for (Proxy proxy : proxies) {
                    if (proxy != null && proxy.type() != Proxy.Type.DIRECT) {
                        return proxy;
                    }
                }
            }
        } catch (Throwable ignored) {
            // URI 非法等：直连兜底。
        }
        return Proxy.NO_PROXY;
    }

    /** localhost / 127.0.0.1 / ::1 / 10.0.2.2 视为本地。 */
    public static boolean isLocalHost(String urlHost) {
        if (urlHost == null) {
            return false;
        }
        String value = urlHost.toLowerCase(Locale.ROOT);
        return "localhost".equals(value)
                || "127.0.0.1".equals(value)
                || "::1".equals(value)
                || "10.0.2.2".equals(value);
    }
}
