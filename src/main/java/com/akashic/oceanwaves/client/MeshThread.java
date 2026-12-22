package com.akashic.oceanwaves.client;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/**
 * A thread que faz a malha do mar de um quadro enquanto a do jogo desenha o resto. Um trabalho por vez. Se na hora de
 * usar a malha a thread ainda nem começou (PC com os núcleos cheios), a própria thread do jogo faz o trabalho: no pior
 * caso o custo é o de antes.
 */
final class MeshThread {

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "OceanWaves mesh");
        t.setDaemon(true);
        return t;
    });
    private FutureTask<Void> running;

    void start(SeaJob job) {
        running = new FutureTask<>(job::mesh, null);
        executor.execute(running);
    }

    /** Espera o trabalho em curso. Falso se não havia nenhum. */
    boolean finish() {
        FutureTask<Void> task = running;
        if (task == null) {
            return false;
        }
        running = null;
        task.run(); // só faz algo se a outra thread ainda não o pegou
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    task.get();
                    return true;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    throw new IllegalStateException(e.getCause());
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread()
                    .interrupt();
            }
        }
    }
}
