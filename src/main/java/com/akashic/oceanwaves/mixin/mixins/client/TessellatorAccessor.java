package com.akashic.oceanwaves.mixin.mixins.client;

import net.minecraft.client.renderer.Tessellator;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Os vértices já prontos entram no Tessellator de uma vez, e não por cinco chamadas cada um. */
@Mixin(Tessellator.class)
public interface TessellatorAccessor {

    @Accessor("rawBuffer")
    int[] oceanwaves$rawBuffer();

    @Accessor("rawBuffer")
    void oceanwaves$rawBuffer(int[] buffer);

    @Accessor(value = "rawBufferSize", remap = false)
    int oceanwaves$rawBufferSize();

    @Accessor(value = "rawBufferSize", remap = false)
    void oceanwaves$rawBufferSize(int size);

    @Accessor("rawBufferIndex")
    int oceanwaves$rawBufferIndex();

    @Accessor("rawBufferIndex")
    void oceanwaves$rawBufferIndex(int index);

    @Accessor("vertexCount")
    int oceanwaves$vertexCount();

    @Accessor("vertexCount")
    void oceanwaves$vertexCount(int count);

    @Accessor("addedVertices")
    int oceanwaves$addedVertices();

    @Accessor("addedVertices")
    void oceanwaves$addedVertices(int count);
}
