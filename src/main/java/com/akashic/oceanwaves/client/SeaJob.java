package com.akashic.oceanwaves.client;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.culling.ClippingHelperImpl;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.world.World;

import com.akashic.oceanwaves.OceanConfig;
import com.akashic.oceanwaves.core.Attenuation;
import com.akashic.oceanwaves.core.FloatBuffer;
import com.akashic.oceanwaves.core.OceanMesher;
import com.akashic.oceanwaves.core.SpectralLod;
import com.akashic.oceanwaves.core.WaveSet;
import com.akashic.oceanwaves.mixin.mixins.client.TessellatorAccessor;

/**
 * A malha do mar de um quadro. A thread do jogo prepara ({@link #begin}, a lista de chunks, {@link #ready}): tudo o que
 * lê o mundo. {@link #mesh} é só conta sobre o que ficou guardado aqui e nas colunas, e pode rodar em outra thread
 * enquanto a do jogo não mexe nas colunas (ela só mexe ao preparar o quadro seguinte, depois de esperar este).
 */
final class SeaJob {

    /** Inteiros por vértice no Tessellator: x, y, z, u, v, cor, normal, luz. */
    private static final int STRIDE = 8;
    private static final boolean LITTLE = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    final boolean shadow;
    final List<OceanChunks.Column> visible = new ArrayList<>();
    final SurfaceShader shader = new SurfaceShader();
    private final EdgeFade edge = new EdgeFade();
    private final FloatBuffer buffer = new FloatBuffer();
    private final double[] neighbours = new double[4];
    private OceanMesher mesher;
    private WaveSet waves;

    double camX, camY, camZ, rest;
    private double t;
    private double minSpacing;
    private int radius, ccx, ccz;
    long prepareNanos;
    int quads;
    /** Os vértices prontos para o Tessellator. */
    private int[] packed = new int[0];
    int vertices;

    // a câmera deste trabalho, para saber se ainda vale na hora do desenho
    private World world;
    private Entity view;
    private float partial;
    private final float[][] planes = new float[6][4];

    SeaJob(boolean shadow) {
        this.shadow = shadow;
    }

    void begin(Minecraft mc, EntityLivingBase view, float partial, WaveSet waves) {
        if (this.waves != waves || mesher == null) {
            mesher = new OceanMesher(waves);
            this.waves = waves;
        }
        world = mc.theWorld;
        this.view = view;
        this.partial = partial;
        // a posição que o RenderManager usa neste quadro (ele só a guarda depois, ao desenhar as entidades)
        camX = lerp(view.lastTickPosX, view.posX, partial);
        camY = lerp(view.lastTickPosY, view.posY, partial);
        camZ = lerp(view.lastTickPosZ, view.posZ, partial);
        rest = ClientSea.restLevel();
        t = ClientSea.time(partial);
        minSpacing = shadow ? Math.max(4, OceanConfig.minSpacing) : OceanConfig.minSpacing;
        float[][] now = ClippingHelperImpl.getInstance().frustum;
        for (int i = 0; i < planes.length; i++) {
            System.arraycopy(now[i], 0, planes[i], 0, 4);
        }
        visible.clear();
        quads = 0;
        vertices = 0;
    }

    private static double lerp(double a, double b, float f) {
        return a + (b - a) * f;
    }

    /** A malha foi feita para esta câmera, este mundo e este mar? */
    boolean matches(Minecraft mc, float partial) {
        EntityLivingBase v = mc.renderViewEntity;
        if (v == null || v != view
            || mc.theWorld != world
            || partial != this.partial
            || waves != ClientSea.waves()
            || camX != lerp(v.lastTickPosX, v.posX, partial)
            || camY != lerp(v.lastTickPosY, v.posY, partial)
            || camZ != lerp(v.lastTickPosZ, v.posZ, partial)) {
            return false;
        }
        float[][] now = ClippingHelperImpl.getInstance().frustum;
        for (int i = 0; i < planes.length; i++) {
            for (int k = 0; k < 4; k++) {
                if (Math.abs(now[i][k] - planes[i][k]) > 1e-3f) {
                    return false;
                }
            }
        }
        return true;
    }

    /** As cores do céu e a faixa da borda do quadro. O último passo na thread do jogo. */
    void ready(World world, EntityLivingBase view, float[] tint, int radius, int ccx, int ccz) {
        shader.frame(world, view, partial, ShaderPacks.inUse(), tint, waves.significantHeight);
        edge.frame(camX, camZ, radius * 16.0, waves);
        this.radius = radius;
        this.ccx = ccx;
        this.ccz = ccz;
    }

    long takePrepareNanos() {
        long n = prepareNanos;
        prepareNanos = 0;
        return n;
    }

    void mesh() {
        if (visible.isEmpty()) {
            return;
        }
        SpectralLod lod = new SpectralLod(camX, camY, camZ, rest, minSpacing, OceanConfig.lodFactor, 2.5, 5.0);
        mesher.grid()
            .beginFrame(t, ccx - radius - 1, ccz - radius - 1, 2 * radius + 3, 2 * radius + 3, 16);
        int n = 0, count = 0;
        for (OceanChunks.Column c : visible) {
            double s = OceanMesher.spacingFor(lod, c.cx, c.cz, minSpacing);
            neighbours[0] = OceanMesher.spacingFor(lod, c.cx - 1, c.cz, minSpacing);
            neighbours[1] = OceanMesher.spacingFor(lod, c.cx + 1, c.cz, minSpacing);
            neighbours[2] = OceanMesher.spacingFor(lod, c.cx, c.cz - 1, minSpacing);
            neighbours[3] = OceanMesher.spacingFor(lod, c.cx, c.cz + 1, minSpacing);
            shader.chunk(c, camX, camY, camZ, rest);
            Attenuation att = OceanConfig.edgeFade ? edge.around(c.shore, c.cx * 16.0, c.cz * 16.0) : c.shore;
            buffer.clear();
            count += mesher.mesh(c.cx, c.cz, s, neighbours, c.open, t, lod, att, shader, buffer);
            n = pack(c, n);
        }
        quads = count;
        vertices = n;
    }

    /** Os vértices de um chunk no formato do Tessellator, relativos à câmera. */
    private int pack(OceanChunks.Column c, int n) {
        int more = buffer.size / OceanMesher.FLOATS;
        if ((n + more) * STRIDE > packed.length) {
            packed = Arrays.copyOf(packed, Math.max(packed.length * 2, (n + more) * STRIDE));
        }
        float[] d = buffer.data;
        int[] p = packed;
        int[] light = c.light;
        boolean lit = !shader.own;
        double ox = c.cx * 16.0 - camX, oy = rest - camY, oz = c.cz * 16.0 - camZ;
        // a textura se repete a cada bloco: a coordenada vai pequena (precisão do float longe da origem)
        float tu = (c.cx & 63) * 16f, tv = (c.cz & 63) * 16f;
        for (int k = 0, o = n * STRIDE; k < buffer.size; k += OceanMesher.FLOATS, o += STRIDE) {
            p[o] = Float.floatToRawIntBits((float) (d[k] + ox));
            p[o + 1] = Float.floatToRawIntBits((float) (d[k + 1] + oy));
            p[o + 2] = Float.floatToRawIntBits((float) (d[k + 2] + oz));
            // a textura acompanha a posição de repouso das partículas da superfície
            p[o + 3] = Float.floatToRawIntBits(tu + d[k + 7]);
            p[o + 4] = Float.floatToRawIntBits(tv + d[k + 8]);
            int rgba = Float.floatToRawIntBits(d[k + 9]);
            p[o + 5] = LITTLE ? Integer.reverseBytes(rgba) : rgba;
            p[o + 6] = (byte) (int) (d[k + 3] * 127) & 255 | ((byte) (int) (d[k + 4] * 127) & 255) << 8
                | ((byte) (int) (d[k + 5] * 127) & 255) << 16;
            if (lit) {
                int col = Math.min(15, Math.max(0, (int) d[k + 7])) + 16 * Math.min(15, Math.max(0, (int) d[k + 8]));
                p[o + 7] = light[col];
            } else {
                p[o + 7] = 0;
            }
        }
        return n + more;
    }

    /** O vetor do Tessellator enquanto ele desenha com o nosso. */
    private int[] lent;

    /**
     * Passa os vértices ao Tessellator (já em {@code startDrawingQuads}). O primeiro vai pelas chamadas de sempre, que
     * dizem quais atributos há; depois o Tessellator lê direto do vetor da malha, que já está no formato dele. Copiar
     * custava um vetor novo por quadro: o Tessellator (o do Angelica também) encolhe o dele no desenho pequeno
     * seguinte.
     * Quem chama devolve o vetor com {@link #release} depois do desenho.
     */
    void fill(Tessellator tess) {
        if (vertices == 0) {
            return;
        }
        int[] p = packed;
        int c = LITTLE ? Integer.reverseBytes(p[5]) : p[5];
        tess.setColorRGBA(c >>> 24, c >> 16 & 255, c >> 8 & 255, c & 255);
        if (!shader.own) {
            tess.setBrightness(p[7]);
        }
        tess.setNormal((byte) p[6] / 127f, (byte) (p[6] >> 8) / 127f, (byte) (p[6] >> 16) / 127f);
        tess.addVertexWithUV(
            Float.intBitsToFloat(p[0]),
            Float.intBitsToFloat(p[1]),
            Float.intBitsToFloat(p[2]),
            Float.intBitsToFloat(p[3]),
            Float.intBitsToFloat(p[4]));
        TessellatorAccessor a = (TessellatorAccessor) tess;
        lent = a.oceanwaves$rawBuffer();
        a.oceanwaves$rawBuffer(p);
        a.oceanwaves$rawBufferSize(p.length);
        a.oceanwaves$rawBufferIndex(vertices * STRIDE);
        a.oceanwaves$vertexCount(vertices);
        a.oceanwaves$addedVertices(a.oceanwaves$addedVertices() + vertices - 1);
    }

    /** Devolve ao Tessellator o vetor dele. */
    void release(Tessellator tess) {
        if (lent != null) {
            TessellatorAccessor a = (TessellatorAccessor) tess;
            a.oceanwaves$rawBuffer(lent);
            a.oceanwaves$rawBufferSize(lent.length);
            lent = null;
        }
    }
}
