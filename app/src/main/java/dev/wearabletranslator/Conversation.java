package dev.wearabletranslator;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Takes finished sentences, translates them in order and has them spoken to the right person.
 *
 * With other phones connected, each phone only listens to its own person. Their sentences go to
 * the other phones instead of to the loudspeaker, and what comes back is spoken in the earphones.
 */
final class Conversation {
    interface Translator {
        String translate(Heard heard, String target, List<Heard> earlier) throws IOException;
    }

    interface Speaker {
        /**
         * Speaks and returns when the sound has ended. `toMe` picks the earphones. `started` runs
         * when sound begins; speaking stops early once `cancelled` returns true.
         */
        void speak(String text, String language, boolean toMe, Runnable started,
                   java.util.function.BooleanSupplier cancelled) throws IOException;
    }

    static final long MAX_AGE_MS = 12_000;
    private static final int CONTEXT = 6;

    private final Config config;
    private final Translator translator;
    private final Speaker speaker;
    private final Consumer<Line> show;
    private final Consumer<String> problem;
    private final LongSupplier clock;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    /** Separate, so sending does not wait until the earphones have finished speaking. */
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Consumer<Heard> phones;
    private final ArrayDeque<Heard> earlier = new ArrayDeque<>();
    private volatile int generation;
    private int nextId;

    Conversation(Config config, int firstId, Translator translator, Speaker speaker,
                 Consumer<Line> show, Consumer<String> problem, LongSupplier clock,
                 Consumer<Heard> phones) {
        this.config = config;
        this.nextId = firstId;
        this.translator = translator;
        this.speaker = speaker;
        this.show = show;
        this.problem = problem;
        this.clock = clock;
        this.phones = phones;
    }

    /** Speech in a language that is neither of the two is ignored. */
    synchronized void handle(Heard heard) {
        boolean mine = heard.language().equals(config.me());
        if (!mine && !heard.language().equals(config.others())) return;
        if (!mine && phones != null) return;  // the other person's own phone hears them better
        String target = mine ? config.others() : config.me();
        Line line = new Line(nextId++, mine, "", heard.language(), target, heard.text(),
                heard.translation(), heard.translation().isEmpty() ? Line.Status.TRANSLATING : Line.Status.READY);
        queue(line, heard, mine && phones != null ? sender : worker);
    }

    /** A sentence from another phone, already translated there. */
    synchronized void handleFrom(String person, Heard heard) {
        if (heard.text().isEmpty()) return;
        boolean understood = heard.language().equals(config.me());
        if (!understood && (!heard.language().equals(config.others()) || heard.translation().isEmpty())) return;
        Line line = new Line(nextId++, false, person, heard.language(), understood ? config.others() : config.me(),
                heard.text(), heard.translation(), understood ? Line.Status.DONE : Line.Status.READY);
        if (understood) show.accept(line);
        else queue(line, heard, worker);
    }

    private void queue(Line line, Heard heard, ExecutorService on) {
        List<Heard> context = new ArrayList<>(earlier);
        earlier.add(heard);
        if (earlier.size() > CONTEXT) earlier.remove();
        int from = generation;
        long since = clock.getAsLong();
        show.accept(line);
        on.execute(() -> work(line, heard, context, from, since));
    }

    /** Stops the current sentence and forgets the ones that are waiting. */
    void discardPending() {
        generation++;
    }

    void close() {
        discardPending();
        worker.shutdown();
        sender.shutdown();
    }

    private void work(Line line, Heard heard, List<Heard> context, int from, long since) {
        try {
            if (from != generation) {
                show.accept(line.with(Line.Status.MUTED));
                return;
            }
            if (clock.getAsLong() - since > MAX_AGE_MS) {
                show.accept(line.with(Line.Status.LATE));
                return;
            }
            if (line.translation().isEmpty()) {
                String text = translator.translate(heard, line.target(), context).trim();
                if (text.isEmpty()) throw new IOException("The service returned no translation");
                line = line.translated(text);
                show.accept(line);
            }
            if (from == generation && line.mine() && phones != null) {
                phones.accept(new Heard(line.source(), line.original(), line.translation()));
            } else if (from == generation) {
                Line spoken = line.with(Line.Status.SPEAKING);
                speaker.speak(line.translation(), line.target(), !line.mine(),
                        () -> show.accept(spoken), () -> from != generation);
            }
            show.accept(line.with(from == generation ? Line.Status.DONE : Line.Status.MUTED));
        } catch (IOException | RuntimeException e) {
            boolean muted = from != generation;
            show.accept(line.with(muted ? Line.Status.MUTED : Line.Status.FAILED));
            if (!muted) problem.accept(explain(e));
        }
    }

    static String explain(Exception e) {
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException
                || e instanceof java.io.InterruptedIOException) {
            return "The internet connection is too slow or missing";
        }
        return e.getMessage() == null ? "Something went wrong with the last sentence" : e.getMessage();
    }
}
