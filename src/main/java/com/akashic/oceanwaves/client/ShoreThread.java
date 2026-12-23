package com.akashic.oceanwaves.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.akashic.oceanwaves.core.ShoreField;

/**
 * A costa dos chunks que mudaram, feita fora da thread do jogo. Um chunk que chega refaz a costa de 25, e num voo eram
 * centenas de contas no mesmo quadro. Um lote por vez, com todos os chunks desatualizados de um mesmo instante, e o
 * lote entra inteiro: com uma parte nova e outra velha, dois vizinhos discordariam na borda comum e a superfície
 * abriria uma fresta. Enquanto o lote não fica pronto, vale a costa anterior.
 */
final class ShoreThread {

    /** As contas são independentes; sobram núcleos para o jogo, o servidor e a malha. */
    private static final int THREADS = Math.max(
        1,
        Math.min(
            3,
            (Runtime.getRuntime()
                .availableProcessors() - 1) / 2));

    private final ExecutorService executor = Executors.newFixedThreadPool(THREADS, r -> {
        Thread t = new Thread(r, "OceanWaves shore");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private Batch running;

    boolean busy() {
        return running != null;
    }

    /** Na thread do jogo: as entradas já são cópias, nada do mundo é lido nas outras threads. */
    void start(List<OceanChunks.Column> columns, List<ShoreInput> inputs) {
        Batch batch = new Batch(columns, inputs);
        running = batch;
        for (int i = 0; i < THREADS; i++) {
            executor.execute(batch);
        }
    }

    /** Na thread do jogo, com a da malha parada: põe o lote no lugar se ele ficou pronto. */
    void collect() {
        Batch batch = running;
        if (batch == null || batch.left.get() > 0) {
            return;
        }
        running = null;
        if (batch.error != null) {
            throw batch.error;
        }
        for (int i = 0; i < batch.done.length; i++) {
            batch.columns.get(i).shore = batch.done[i];
        }
    }

    private static final class Batch implements Runnable {

        private final List<OceanChunks.Column> columns;
        private final List<ShoreInput> inputs;
        private final ShoreField[] done;
        private final AtomicInteger next = new AtomicInteger();
        /** Os que faltam. A última escrita de cada conta: quem lê zero vê todos os resultados. */
        private final AtomicInteger left;
        private volatile RuntimeException error;

        Batch(List<OceanChunks.Column> columns, List<ShoreInput> inputs) {
            this.columns = new ArrayList<>(columns);
            this.inputs = new ArrayList<>(inputs);
            done = new ShoreField[inputs.size()];
            left = new AtomicInteger(done.length);
        }

        @Override
        public void run() {
            for (int i; (i = next.getAndIncrement()) < done.length;) {
                try {
                    done[i] = inputs.get(i)
                        .build();
                } catch (RuntimeException e) {
                    error = e;
                } finally {
                    left.decrementAndGet();
                }
            }
        }
    }
}
