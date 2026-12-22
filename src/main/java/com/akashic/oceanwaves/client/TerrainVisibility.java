package com.akashic.oceanwaves.client;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * O que o terreno deixa ver, segundo o Celeritas do Angelica ({@code isBoxVisible}: alguma seção tocada pela caixa está
 * na lista visível da câmera). Por reflexão, sem depender do Angelica; sem ele, nada se sabe e nada é escondido.
 */
final class TerrainVisibility {

    private static final MethodHandle INSTANCE;
    private static final MethodHandle VISIBLE;
    private static boolean broken;

    static {
        MethodHandle instance = null, visible = null;
        try {
            Class<?> c = Class.forName("com.gtnewhorizons.angelica.rendering.celeritas.CeleritasWorldRenderer");
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            visible = lookup
                .unreflect(
                    c.getMethod(
                        "isBoxVisible",
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class))
                .asType(
                    MethodType.methodType(
                        boolean.class,
                        Object.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class,
                        double.class));
            instance = lookup.unreflect(c.getMethod("getInstanceOrNull"))
                .asType(MethodType.methodType(Object.class));
        } catch (ReflectiveOperationException | LinkageError e) {
            instance = null;
        }
        INSTANCE = instance;
        VISIBLE = visible;
        broken = instance == null || "false".equals(System.getProperty("oceanwaves.terrainCulling"));
    }

    private TerrainVisibility() {}

    static boolean known() {
        return !broken;
    }

    static boolean visible(double x0, double y0, double z0, double x1, double y1, double z1) {
        try {
            Object renderer = (Object) INSTANCE.invokeExact();
            return renderer == null || (boolean) VISIBLE.invokeExact(renderer, x0, y0, z0, x1, y1, z1);
        } catch (Throwable e) {
            // outro Angelica, outra estrutura: daqui em diante, não esconder nada
            broken = true;
            com.akashic.oceanwaves.OceanWavesMod.LOG.warn("Recorte do mar pelo terreno desligado: {}", e.toString());
            return true;
        }
    }
}
