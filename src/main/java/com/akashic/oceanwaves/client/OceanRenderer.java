package com.akashic.oceanwaves.client;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.culling.Frustrum;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.world.World;

import org.lwjgl.opengl.GL11;

import com.akashic.oceanwaves.OceanConfig;
import com.akashic.oceanwaves.OceanWavesMod;
import com.akashic.oceanwaves.core.WaveSet;

/**
 * Desenha a superfície do mar, logo depois da água translúcida do terreno (o passe 1 de
 * {@code RenderGlobal.sortAndRender}).
 *
 * <p>
 * Por quadro: os chunks de mar dentro do alcance e do campo de visão, do mais perto para o mais longe; para cada
 * um, o espaçamento que a distância pede, a malha ({@link SeaJob}) com a atenuação da costa do chunk, e os
 * vértices no {@link Tessellator} (que o Angelica intercepta e desenha no pipeline dele, com ou sem shader). A cor de
 * cada vértice leva a cor da água do bioma, a luz do mundo (mapa de luz), e, sem shader, um sombreamento: difusa do
 * sol, reflexo do céu pelo termo de Fresnel (Schlick), brilho especular do sol (Blinn-Phong) e a espuma das cristas.
 * A profundidade é escrita (com os chunks do mais perto para o mais longe, a crista da frente esconde o vale de trás).
 */
public final class OceanRenderer {

    public static final OceanRenderer INSTANCE = new OceanRenderer();

    private final OceanChunks chunks = new OceanChunks();
    private final WaterTexture texture = new WaterTexture();
    private final SeaJob main = new SeaJob(false);
    private final SeaJob shadowJob = new SeaJob(true);
    private final MeshThread worker = new MeshThread();
    private final ShoreThread shores = new ShoreThread();
    private final List<OceanChunks.Column> stale = new ArrayList<>();
    private final List<ShoreInput> inputs = new ArrayList<>();
    private final ViewCone cone = new ViewCone();
    private int meshedVersion = -1;
    private boolean failed;

    // medidas, para o F3
    long lastMeshNanos;
    long lastDrawNanos;
    /** Só o {@code Tessellator.draw()} (o que o GL faz); o resto do envio é montar os vértices na CPU. */
    long lastGlNanos;
    private double avgGl;
    int lastChunks;
    int lastQuads;
    private double avgMesh;
    private double avgDraw;

    private static final long REBUILD_BUDGET_NANOS = 3_000_000L;
    private static final long LIGHT_INTERVAL_NANOS = 50_000_000L;
    private long lastLight;
    private int[] spiral = new int[0];
    private int spiralRadius = -1;

    private OceanRenderer() {}

    /** Os deslocamentos (dx, dz) dentro do raio, do mais perto para o mais longe. */
    private int[] spiral(int radius) {
        if (radius != spiralRadius) {
            java.util.List<int[]> list = new ArrayList<>();
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (dx * dx + dz * dz <= radius * radius + 1) {
                        list.add(new int[] { dx, dz });
                    }
                }
            }
            list.sort((a, b) -> Integer.compare(a[0] * a[0] + a[1] * a[1], b[0] * b[0] + b[1] * b[1]));
            spiral = new int[list.size() * 2];
            for (int i = 0; i < list.size(); i++) {
                spiral[2 * i] = list.get(i)[0];
                spiral[2 * i + 1] = list.get(i)[1];
            }
            spiralRadius = radius;
        }
        return spiral;
    }

    OceanChunks chunks() {
        return chunks;
    }

    void resetAverages() {
        calls = 0;
        avgMesh = lastMeshNanos;
        avgDraw = lastDrawNanos;
        avgGl = lastGlNanos;
    }

    double averageMeshMs() {
        return avgMesh / 1e6;
    }

    double averageGlMs() {
        return avgGl / 1e6;
    }

    double averageDrawMs() {
        return avgDraw / 1e6;
    }

    // diagnóstico (harness): chamadas, programa GL e fase do Iris no último desenho
    int calls;
    int lastProgram = -1;
    String lastPhase = "?";
    double lastCamX, lastCamZ;

    /**
     * Chamado com a câmera do quadro pronta e antes do terreno (o fim de {@code clipRenderersByFrustum}): escolhe os
     * chunks e manda a conta da malha para a outra thread. Enquanto o jogo desenha o terreno, as entidades e os blocos
     * com desenho próprio, a malha fica pronta. É a malha deste mesmo quadro: mesma câmera, mesmo instante.
     */
    public void beginFrame(float partialTicks) {
        if (failed || !async || !ClientSea.active() || ShaderPacks.inUse()) {
            return;
        }
        try {
            worker.finish();
            if (prepare(main, partialTicks)) {
                worker.start(main);
            }
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    /** Chamado no fim do passe 1 do terreno. */
    public void render(float partialTicks) {
        if (failed || !ClientSea.active()) {
            return;
        }
        boolean shadow = ShaderPacks.inUse() && ShaderPacks.renderingShadowPass();
        if (shadow && !OceanConfig.waterShadows) {
            return;
        }
        if (!shadow) {
            calls++;
        }
        try {
            draw(partialTicks, shadow);
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    /** Nunca derrubar o jogo por causa do mar: desliga e explica. */
    private void fail(RuntimeException e) {
        failed = true;
        OceanWavesMod.LOG.error("O desenho do mar falhou e foi desligado nesta sessão", e);
    }

    /** Desligar com {@code -Doceanwaves.asyncMesh=false}: a malha volta a ser feita na hora do desenho. */
    static volatile boolean async = !"false".equals(System.getProperty("oceanwaves.asyncMesh"));

    /** Desligar com {@code -Doceanwaves.asyncShore=false}: a costa volta a ser feita na thread do jogo. */
    static volatile boolean asyncShore = !"false".equals(System.getProperty("oceanwaves.asyncShore"));

    /** Até este tanto de chunks a costa é feita na hora: custa menos que passar adiante, e sai já neste quadro. */
    private static final int FEW_SHORES = 2;

    private long frame;

    /** Um quadro novo (RenderTickEvent). */
    public void newFrame() {
        frame++;
    }

    /*
     * Com shaderpack o passe translúcido do terreno roda também na passagem de sombra. Ali o mar vai com uma malha
     * grossa própria (células de 4 blocos ou mais: o mapa de sombra tem pouca resolução, e com shaderpack cada vértice
     * custa caro no Tessellator do Angelica), sem recorte da câmera (a luz vê o que a câmera não vê).
     */
    private void draw(float partial, boolean shadow) {
        Minecraft mc = Minecraft.getMinecraft();
        long t0 = System.nanoTime();
        SeaJob job = shadow ? shadowJob : main;
        // a malha adiantada só vale para esta mesma câmera (outro desenho do mundo no mesmo quadro tem a dele)
        if (!worker.finish() || shadow || !job.matches(mc, partial)) {
            if (!prepare(job, partial)) {
                return;
            }
            job.mesh();
        }
        long t1 = System.nanoTime();
        submit(mc, mc.theWorld, partial, job);
        long t2 = System.nanoTime();
        if (shadow) {
            // as medidas do F3 e do harness são as da passagem principal
            return;
        }
        // o que a thread do jogo gastou: escolher os chunks e esperar a malha (ou fazê-la)
        lastMeshNanos = t1 - t0 + job.takePrepareNanos();
        lastDrawNanos = t2 - t1;
        lastChunks = job.visible.size();
        lastQuads = job.quads;
        avgMesh += (lastMeshNanos - avgMesh) * 0.05;
        avgDraw += (lastDrawNanos - avgDraw) * 0.05;
        avgGl += (lastGlNanos - avgGl) * 0.05;
    }

    /** Tudo o que lê o mundo, na thread do jogo: chunks, costa, luz e as cores do céu. Falso: nada a desenhar. */
    private boolean prepare(SeaJob job, float partial) {
        Minecraft mc = Minecraft.getMinecraft();
        World world = mc.theWorld;
        EntityLivingBase view = mc.renderViewEntity;
        if (world == null || view == null) {
            return false;
        }
        boolean shadow = job.shadow;
        long t0 = System.nanoTime();
        chunks.attach(world);
        WaveSet waves = ClientSea.waves();
        if (ClientSea.version() != meshedVersion) {
            meshedVersion = ClientSea.version();
            chunks.invalidateAll();
        }
        job.begin(mc, view, partial, waves);
        double camX = job.camX, camY = job.camY, camZ = job.camZ;
        lastCamX = camX;
        lastCamZ = camZ;
        double rest = job.rest;
        int radius = mc.gameSettings.renderDistanceChunks;
        int ccx = (int) Math.floor(camX) >> 4, ccz = (int) Math.floor(camZ) >> 4;
        chunks.prune(ccx, ccz, radius);
        Frustrum frustum = new Frustrum();
        frustum.setPosition(camX, camY, camZ);
        double reach = waves.maxAmplitude + waves.meanLevel + 1;
        List<OceanChunks.Column> visible = job.visible;
        boolean shaders = ShaderPacks.inUse();
        if (shaders) {
            cone.set(mc, view, partial, camX, camY, camZ);
        }
        double coneRadius = Math.sqrt(12 * 12 * 2 + reach * reach);
        int rebuilds = 0;
        // Do mais perto para o mais longe, com um orçamento de tempo (não de contagem): a face de cima da água
        // vanilla já some em todo chunk de mar, então cada chunk ainda não lido é um buraco; num quadro lento (PC
        // fraco, shaderpack, logo depois de um teleporte) um limite fixo por quadro deixava buracos por dezenas de
        // segundos.
        int[] order = spiral(radius);
        stale.clear();
        long budget = t0 + REBUILD_BUDGET_NANOS;
        for (int o = 0; o < order.length; o += 2) {
            int dx = order[o], dz = order[o + 1];
            OceanChunks.Column c = chunks.get(ccx + dx, ccz + dz);
            if (!c.dirty && chunks.arrived(c)) {
                c.dirty = true;
            }
            if (c.dirty) {
                if (rebuilds >= OceanConfig.rebuildsPerFrame && dx * dx + dz * dz > 4 && System.nanoTime() > budget) {
                    continue;
                }
                chunks.rebuild(c);
                rebuilds++;
            }
            if (!c.any) {
                continue;
            }
            if (c.shoreDirty || c.shore == null) {
                stale.add(c);
            }
            double x0 = c.cx * 16.0, z0 = c.cz * 16.0;
            AxisAlignedBB box = AxisAlignedBB
                .getBoundingBox(x0 - 4, rest - reach, z0 - 4, x0 + 20, rest + reach, z0 + 20);
            // com shaderpack o Iris não atualiza o frustum vanilla (ClippingHelperImpl) para a câmera: visto no
            // BSL, ele descartava quase todos os chunks. Ali o recorte fica com o pipeline do pack.
            if (shadow) {
                // a luz vê o que a câmera não vê: tudo no alcance
            } else if (shaders ? !cone.contains(x0 + 8, rest, z0 + 8, coneRadius)
                : !frustum.isBoundingBoxInFrustum(box) || hiddenByTerrain(c, rest, reach)) {
                    continue;
                }
            visible.add(c);
        }
        // do mais perto para o mais longe
        visible.sort((a, b) -> Double.compare(dist2(a, camX, camZ), dist2(b, camX, camZ)));
        updateShores(waves);
        // um chunk que acabou de chegar aparece quando a primeira costa dele fica pronta (um ou dois quadros)
        visible.removeIf(c -> c.shore == null);
        // a luz muda devagar: alguns chunks por vez, no máximo 20 vezes por segundo (o mundo não muda mais rápido que
        // isso; por quadro, o custo crescia com o FPS)
        if (!visible.isEmpty() && t0 - lastLight >= LIGHT_INTERVAL_NANOS) {
            lastLight = t0;
            for (int i = 0; i < 3; i++) {
                OceanChunks.Column r = visible.get(Math.floorMod(chunks.nextLightCursor(), visible.size()));
                // a cada volta, um dos três relê as colunas também (mudanças de bloco cujo aviso se perdeu)
                if (i == 0) {
                    chunks.refresh(r);
                } else {
                    chunks.refreshLight(r);
                }
            }
        }
        job.ready(world, view, texture.tint(), radius, ccx, ccz);
        job.prepareNanos = System.nanoTime() - t0;
        return true;
    }

    /**
     * Os chunks desatualizados do alcance todo, à vista ou não: ao virar a câmera eles têm de concordar com os outros.
     */
    private void updateShores(WaveSet waves) {
        shores.collect();
        if (shores.busy()) {
            return;
        }
        // o lote que acabou de entrar pode ter dado a primeira costa a alguns destes
        stale.removeIf(c -> !c.shoreDirty && c.shore != null);
        if (stale.isEmpty()) {
            return;
        }
        if (!asyncShore || stale.size() <= FEW_SHORES) {
            for (OceanChunks.Column c : stale) {
                c.shore = chunks.shoreInput(c, waves)
                    .build();
            }
            return;
        }
        inputs.clear();
        for (OceanChunks.Column c : stale) {
            inputs.add(chunks.shoreInput(c, waves));
        }
        shores.start(stale, inputs);
        inputs.clear();
    }

    /**
     * O terreno tapa este chunk de mar inteiro (dentro de casa, em caverna, no porão de um navio de pedra)? Quem sabe é
     * o Celeritas do Angelica, que já percorre as seções visíveis da câmera. A resposta dele pode vir um ou dois
     * quadros atrasada: um chunk só some depois de {@link #HIDE_AFTER_NANOS} escondido, e volta na hora.
     */
    private boolean hiddenByTerrain(OceanChunks.Column c, double rest, double reach) {
        double x0 = c.cx * 16.0, z0 = c.cz * 16.0;
        long now = System.nanoTime();
        if (!TerrainVisibility.known()
            || TerrainVisibility.visible(x0 - 2, rest - reach, z0 - 2, x0 + 18, rest + reach, z0 + 18)) {
            c.seenAt = now;
            return false;
        }
        return now - c.seenAt > HIDE_AFTER_NANOS;
    }

    private static final long HIDE_AFTER_NANOS = 500_000_000L;

    private static double dist2(OceanChunks.Column c, double x, double z) {
        double dx = c.cx * 16 + 8 - x, dz = c.cz * 16 + 8 - z;
        return dx * dx + dz * dz;
    }

    private void submit(Minecraft mc, World world, float partial, SeaJob job) {
        if (job.vertices == 0) {
            return;
        }
        boolean own = job.shader.own;
        boolean depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
        if (!own) {
            mc.entityRenderer.enableLightmap(partial);
        }
        texture.bind();
        GL11.glEnable(GL11.GL_BLEND);
        OpenGlHelper.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, 1, 0);
        GL11.glDepthMask(true);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glShadeModel(GL11.GL_SMOOTH);
        GL11.glColor4f(1, 1, 1, 1);
        Tessellator tess = Tessellator.instance;
        if (!own && ShaderPacks.inUse()) {
            IrisBridge.begin();
        }
        try {
            tess.startDrawingQuads();
            job.fill(tess);
            long d0 = System.nanoTime();
            lastProgram = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL20.GL_CURRENT_PROGRAM);
            lastPhase = IrisBridge.phase();
            tess.draw();
            lastGlNanos = System.nanoTime() - d0;
        } finally {
            job.release(tess);
            IrisBridge.end();
            GL11.glDepthMask(depthMask);
            if (cull) {
                GL11.glEnable(GL11.GL_CULL_FACE);
            }
            if (!blend) {
                GL11.glDisable(GL11.GL_BLEND);
            }
            if (!own) {
                mc.entityRenderer.disableLightmap(partial);
            }
            mc.getTextureManager()
                .bindTexture(TextureMap.locationBlocksTexture);
        }
    }

    void onWorldChange() {
        texture.delete();
        failed = false;
    }
}
