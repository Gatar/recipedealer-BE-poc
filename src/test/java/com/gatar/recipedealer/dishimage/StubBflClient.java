package com.gatar.recipedealer.dishimage;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.gatar.recipedealer.common.Images;

/** Scripted FLUX: a distinct JPEG per call unless an exception is queued; records every request. */
public class StubBflClient implements BflClient {

    public final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Deque<BflException> failures = new ArrayDeque<>();
    private final AtomicInteger counter = new AtomicInteger();

    public synchronized void reset() {
        requests.clear();
        failures.clear();
    }

    public synchronized void willFail(BflException e) {
        failures.add(e);
    }

    @Override
    public synchronized Image generate(Request request) throws BflException {
        requests.add(request);
        BflException failure = failures.poll();
        if (failure != null) {
            throw failure;
        }
        return new Image(jpeg(counter.incrementAndGet()), "image/jpeg", new BigDecimal("1.5"), 3000);
    }

    private static byte[] jpeg(int n) {
        BufferedImage image = new BufferedImage(1024, 768, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color((n * 47) % 256, (n * 91) % 256, (n * 13) % 256));
        g.fillRect(0, 0, 1024, 768);
        g.setColor(Color.WHITE);
        g.fillOval(200 + n % 300, 150, 500, 400);
        g.dispose();
        try {
            return Images.jpeg(image);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
