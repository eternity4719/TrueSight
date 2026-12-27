package me.albert.truesight;

import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.event.Event;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 26.4 起 Fabric 的 COLLECT_SUBMITS 回调参数接口从 LevelRenderContext 改名成 LevelSubmitContext
 * (方法名没变:levelState / poseStack / submitNodeCollector)。这里用动态代理 + 反射登记监听,
 * 编译期不绑死任何一个版本的上下文接口,一个 jar 就能同时跑 26.1 ~ 26.4.1。
 */
final class LevelRenderBridge {

    private static boolean disabled;

    private LevelRenderBridge() {
    }

    static void register() {
        Class<?> listenerClass;
        try {
            listenerClass = Class.forName(
                    "net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents$CollectSubmits");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("Missing Fabric LevelRenderEvents.CollectSubmits", e);
        }
        Object listener = Proxy.newProxyInstance(listenerClass.getClassLoader(), new Class<?>[]{listenerClass},
                (proxy, method, args) -> {
                    if (method.getName().equals("collectSubmits") && args != null && args.length == 1) {
                        dispatch(args[0]);
                        return null;
                    }
                    return switch (method.getName()) {
                        case "toString" -> "truesight-render-listener";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> null;
                    };
                });
        @SuppressWarnings({"rawtypes", "unchecked"})
        Event event = LevelRenderEvents.COLLECT_SUBMITS;
        event.register(listener);
    }

    private static void dispatch(Object context) {
        if (disabled) return;
        try {
            TrueSight.onRender(
                    (LevelRenderState) fromContext(context, "levelState"),
                    (PoseStack) fromContext(context, "poseStack"),
                    (SubmitNodeCollector) fromContext(context, "submitNodeCollector"));
        } catch (Throwable t) {
            disabled = true;
            System.err.println("[TrueSight] Render hook failed, ESP disabled: " + t);
            t.printStackTrace();
        }
    }

    private static Object fromContext(Object context, String name) throws ReflectiveOperationException {
        Method m = contextInterface().getMethod(name);
        return m.invoke(context);
    }

    private static Class<?> contextInterface() throws ClassNotFoundException {
        try {
            return Class.forName("net.fabricmc.fabric.api.client.rendering.v1.level.LevelSubmitContext");
        } catch (ClassNotFoundException ignored) {
            return Class.forName("net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext");
        }
    }
}