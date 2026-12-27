package me.albert.truesight;

import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;

/**
 * 透视用的两个渲染层,都去掉深度测试(隔墙可见):
 * ESP_QUADS 是原版 DEBUG_QUADS 的底子画填充方块;ESP_LINES 是原版 LINES 的底子画射线(线宽按顶点给,normal 填线的方向)。
 *
 * <p>26.1 起这几代渲染管线 API 互不兼容,一个 jar 要同时跑 26.1 ~ 26.4.1 就不能在编译期写死任何一家的类:
 * <ul>
 *   <li>26.1 / 26.2: {@code com.mojang.blaze3d.pipeline.RenderPipeline} + {@code RenderPipelines.DEBUG_FILLED_SNIPPET/LINES_SNIPPET};</li>
 *   <li>26.3: 管线搬到 {@code com.mojang.renderpearl.api.pipeline.RenderPipeline},原版 snippet 还在,但都是私有成员;</li>
 *   <li>26.4 / 26.4.1: 管线在 {@code net.minecraft.client.renderer.pipeline.RenderPipelines} 里按参数动态生成,
 *       没有可直接继承的 snippet,只能在 GLOBALS_SNIPPET 上照着原版 debugPrimitive / lines 的配方重新拼一条。</li>
 * </ul>
 * 所以这里按运行时探测到的版本走对应分支,统一用反射建管线;只有 {@code RenderType.create} 沿用 accesswidener 放开的直接调用
 * (三个版本签名一致)。withLocation 必须传 Identifier:String 重载会自动套 minecraft: 命名空间,带冒号的串直接非法。
 */
public final class TrueSightRenderTypes {

    private static final int GENERATION = detectGeneration();

    public static final RenderType ESP_QUADS = create("truesight:esp_quads",
            Identifier.fromNamespaceAndPath("truesight", "pipeline/esp_quads"), true);

    public static final RenderType ESP_LINES = create("truesight:esp_lines",
            Identifier.fromNamespaceAndPath("truesight", "pipeline/esp_lines"), false);

    private TrueSightRenderTypes() {
    }

    /** 提前触发类初始化,让管线在客户端启动阶段就注册好,而不是等第一次进世界渲染。 */
    public static void init() {
    }

    /** 4 = 26.4/26.4.1;3 = 26.3;2 = 26.1/26.2。 */
    private static int detectGeneration() {
        try {
            Class<?> setup = Class.forName("net.minecraft.client.renderer.rendertype.RenderSetup");
            for (Method m : setup.getMethods()) {
                if (m.getName().equals("nonOitBuilder") && m.getParameterCount() == 1) return 4;
            }
            try {
                Class.forName("com.mojang.renderpearl.api.pipeline.RenderPipeline");
                return 3;
            } catch (ClassNotFoundException e) {
                return 2;
            }
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("TrueSight requires Minecraft 26.1 or newer", e);
        }
    }

    private static RenderType create(String typeName, Identifier pipelineLocation, boolean filled) {
        try {
            Object pipeline;
            if (GENERATION == 4) {
                pipeline = buildPipeline264(filled, pipelineLocation);
            } else if (GENERATION == 3) {
                pipeline = inheritPipeline("net.minecraft.client.renderer.RenderPipelines",
                        "com.mojang.renderpearl.api.pipeline.RenderPipeline", filled, pipelineLocation);
            } else {
                pipeline = inheritPipeline("net.minecraft.client.renderer.RenderPipelines",
                        "com.mojang.blaze3d.pipeline.RenderPipeline", filled, pipelineLocation);
            }
            Object setupBuilder = GENERATION == 4
                    ? staticCall(RenderSetup.class, "nonOitBuilder", pipeline)
                    : staticCall(RenderSetup.class, "builder", pipeline);
            if (filled) call(setupBuilder, "sortOnUpload");
            Object setup = call(setupBuilder, "createRenderSetup");
            return RenderType.create(typeName, (RenderSetup) setup);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to create TrueSight render type " + typeName, e);
        }
    }

    /** 26.1 ~ 26.3:继承原版 DEBUG_FILLED / LINES 的 snippet,换成无深度测试、不剔除,再注册进原版管线表。 */
    private static Object inheritPipeline(String pipelinesClassName, String pipelineClassName,
                                          boolean filled, Identifier location) throws ReflectiveOperationException {
        Class<?> pipelines = Class.forName(pipelinesClassName);
        Class<?> pipeline = Class.forName(pipelineClassName);
        Object snippet = staticField(pipelines, filled ? "DEBUG_FILLED_SNIPPET" : "LINES_SNIPPET");
        Object builder = staticCall(pipeline, "builder", snippet);
        call(builder, "withLocation", location);
        if (GENERATION == 3 && !filled) {
            // 26.3 起 LINES_SNIPPET 不再自带颜色目标,原版 LINES 是在建管线时补上的
            call(builder, "withColorTargetState", translucentColorTarget());
        }
        call(builder, "withDepthStencilState", Optional.empty());
        call(builder, "withCull", false);
        Object built = call(builder, "build");
        staticCall(pipelines, "register", built);
        return built;
    }

    /** 26.4 / 26.4.1:照着原版 debugPrimitive / lines 的配方,在 GLOBALS_SNIPPET 上从头拼一条。 */
    private static Object buildPipeline264(boolean filled, Identifier location) throws ReflectiveOperationException {
        Class<?> pipeline = Class.forName("com.mojang.blaze3d.pipeline.RenderPipeline");
        Class<?> pipelines = Class.forName("net.minecraft.client.renderer.pipeline.RenderPipelines");
        Class<?> bindGroups = Class.forName("net.minecraft.client.renderer.BindGroupLayouts");
        Class<?> topology = Class.forName("com.mojang.renderpearl.api.pipeline.PrimitiveTopology");
        Class<?> vertexFormats = Class.forName("com.mojang.blaze3d.vertex.DefaultVertexFormat");

        Object builder = staticCall(pipeline, "builder", staticField(pipelines, "GLOBALS_SNIPPET"));
        call(builder, "withBindGroupLayout", staticField(bindGroups, "PROJECTION"));
        call(builder, "withBindGroupLayout", staticField(bindGroups, "DYNAMIC_TRANSFORMS"));
        if (!filled) call(builder, "withBindGroupLayout", staticField(bindGroups, "FOG"));
        String shader = filled ? "core/position_color" : "core/rendertype_lines";
        call(builder, "withVertexShader", shader);
        call(builder, "withFragmentShader", shader);
        call(builder, "withColorTargetState", translucentColorTarget());
        call(builder, "withCull", false);
        call(builder, "withVertexBinding", 0,
                staticField(vertexFormats, filled ? "POSITION_COLOR" : "POSITION_COLOR_NORMAL_LINE_WIDTH"));
        call(builder, "withPrimitiveTopology", staticField(topology, filled ? "QUADS" : "LINES"));
        call(builder, "withDepthStencilState", Optional.empty());
        call(builder, "withLocation", location);
        return call(builder, "build");
    }

    private static Object translucentColorTarget() throws ReflectiveOperationException {
        Class<?> colorTargetState = Class.forName("com.mojang.renderpearl.api.pipeline.ColorTargetState");
        Class<?> blendFunction = Class.forName("com.mojang.renderpearl.api.pipeline.BlendFunction");
        return colorTargetState.getConstructor(blendFunction).newInstance(staticField(blendFunction, "TRANSLUCENT"));
    }

    // ===== 跨版本反射工具:参数类型会变,不能写死 getMethod 的签名 =====

    private static Object staticField(Class<?> owner, String name) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static Method findMethod(Class<?> owner, String name, Object[] args) throws NoSuchMethodException {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && accepts(m, args)) return m;
            }
        }
        for (Method m : owner.getMethods()) {
            if (m.getName().equals(name) && accepts(m, args)) return m;
        }
        throw new NoSuchMethodException(owner.getName() + "." + name + " with " + java.util.Arrays.toString(args));
    }

    private static boolean accepts(Method m, Object[] args) {
        Class<?>[] params = m.getParameterTypes();
        if (!m.isVarArgs()) {
            if (params.length != args.length) return false;
            for (int i = 0; i < params.length; i++) {
                if (!compatible(params[i], args[i])) return false;
            }
            return true;
        }
        int fixed = params.length - 1;
        if (args.length < fixed) return false;
        for (int i = 0; i < fixed; i++) {
            if (!compatible(params[i], args[i])) return false;
        }
        if (args.length == params.length && args[fixed] != null && params[fixed].isInstance(args[fixed])) return true;
        Class<?> component = params[fixed].getComponentType();
        for (int i = fixed; i < args.length; i++) {
            if (!compatible(component, args[i])) return false;
        }
        return true;
    }

    private static boolean compatible(Class<?> param, Object arg) {
        if (arg == null) return !param.isPrimitive();
        if (param.isInstance(arg)) return true;
        if (param == int.class) return arg instanceof Integer;
        if (param == boolean.class) return arg instanceof Boolean;
        if (param == long.class) return arg instanceof Long;
        if (param == float.class) return arg instanceof Float;
        if (param == double.class) return arg instanceof Double;
        return false;
    }

    private static Object[] adapt(Method m, Object[] args) {
        if (!m.isVarArgs()) return args;
        Class<?>[] params = m.getParameterTypes();
        int fixed = params.length - 1;
        if (args.length == params.length && args[fixed] != null && params[fixed].isInstance(args[fixed])) return args;
        Object array = Array.newInstance(params[fixed].getComponentType(), args.length - fixed);
        for (int i = fixed; i < args.length; i++) {
            Array.set(array, i - fixed, args[i]);
        }
        Object[] out = new Object[params.length];
        System.arraycopy(args, 0, out, 0, fixed);
        out[fixed] = array;
        return out;
    }

    private static Object call(Object target, String name, Object... args) throws ReflectiveOperationException {
        Method m = findMethod(target.getClass(), name, args);
        m.setAccessible(true);
        return m.invoke(target, adapt(m, args));
    }

    private static Object staticCall(Class<?> owner, String name, Object... args) throws ReflectiveOperationException {
        Method m = findMethod(owner, name, args);
        m.setAccessible(true);
        return m.invoke(null, adapt(m, args));
    }
}