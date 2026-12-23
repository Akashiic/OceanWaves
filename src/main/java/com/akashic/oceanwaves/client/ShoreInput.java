package com.akashic.oceanwaves.client;

import com.akashic.oceanwaves.core.ShoreField;
import com.akashic.oceanwaves.core.WaveSet;

/** As colunas de um chunk e da folga em volta, copiadas na thread do jogo, e o mar para o qual a costa vale. */
final class ShoreInput {

    private final int originX;
    private final int originZ;
    private final int size;
    final boolean[] open;
    final float[] depth;
    private final double shoreWidth = ClientSea.shoreWidth();
    private final double breakerIndex = ClientSea.breakerIndex();
    private final WaveSet waves;

    ShoreInput(int originX, int originZ, int size, WaveSet waves) {
        this.originX = originX;
        this.originZ = originZ;
        this.size = size;
        this.waves = waves;
        open = new boolean[size * size];
        depth = new float[size * size];
    }

    ShoreField build() {
        return ShoreField.build(
            originX,
            originZ,
            size,
            size,
            open,
            depth,
            shoreWidth,
            breakerIndex,
            waves.significantHeight,
            waves.lipschitz,
            waves.maxDisplacement);
    }
}
