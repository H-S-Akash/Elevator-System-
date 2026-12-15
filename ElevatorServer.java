import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Elevator Control System modelled as a Finite State Machine (Moore machine).
 *
 * States  Q = { IDLE, MOVING_UP, MOVING_DOWN, DOOR_OPEN }
 * Inputs  Sigma = { REQUEST(f), TICK }
 * Start   q0 = IDLE (floor 0)
 * delta   implemented in ElevatorFSM.tick()
 *
 * Run:   javac ElevatorServer.java && java ElevatorServer
 * Open:  http://localhost:8080
 */
public class ElevatorServer {

    enum State { IDLE, MOVING_UP, MOVING_DOWN, DOOR_OPEN }

    // ---------------------------------------------------------------
    // The automaton
    // ---------------------------------------------------------------
    static class ElevatorFSM {
        static final int FLOORS = 5;          // floors 0..4
        static final int DOOR_TICKS = 2;      // ticks the door stays open

        private State state = State.IDLE;
        private int floor = 0;
        private int doorTimer = 0;
        private boolean lastDirUp = true;
        private final TreeSet<Integer> requests = new TreeSet<>();
        private final LinkedList<String> log = new LinkedList<>();
        private final LinkedList<Transition> trace = new LinkedList<>();
        private Transition lastTransition = null;
        private int step = 0;
        private int seq = 0;

        static class Transition {
            final int seq;
            final String from;
            final String to;
            final String input;
            final int floor;

            Transition(int seq, String from, String to, String input, int floor) {
                this.seq = seq;
                this.from = from;
                this.to = to;
                this.input = input;
                this.floor = floor;
            }

            String toJson() {
                return "{\"seq\":" + seq
                    + ",\"from\":\"" + from + "\""
                    + ",\"to\":\"" + to + "\""
                    + ",\"input\":\"" + input.replace("\\", "\\\\").replace("\"", "'") + "\""
                    + ",\"floor\":" + floor + "}";
            }
        }

        synchronized void request(int f) {
            if (f < 0 || f >= FLOORS) return;
            if (state == State.DOOR_OPEN && f == floor) {
                doorTimer = DOOR_TICKS;       // re-open door
                recordSelfLoop("REQUEST(" + f + ")", "REQUEST(" + f + ") at current floor -> door timer reset");
                return;
            }
            if (state == State.IDLE && f == floor) {
                openDoor("REQUEST(" + f + ")", "REQUEST(" + f + ")");
                return;
            }
            if (requests.add(f)) addLog("REQUEST(" + f + ") queued " + requests);
        }

        /** One application of the transition function delta(q, TICK). */
        synchronized void tick() {
            switch (state) {
                case IDLE -> {
                    if (!requests.isEmpty()) {
                        State next = decideDirection();
                        transition(next, "TICK", "TICK: pending requests " + requests);
                    }
                }
                case MOVING_UP -> {
                    floor++;
                    arriveOrContinue();
                }
                case MOVING_DOWN -> {
                    floor--;
                    arriveOrContinue();
                }
                case DOOR_OPEN -> {
                    doorTimer--;
                    if (doorTimer <= 0) {
                        if (requests.isEmpty()) transition(State.IDLE, "TICK", "TICK: no requests, door closes");
                        else transition(decideDirection(), "TICK", "TICK: door closes, serve " + requests);
                    } else {
                        recordSelfLoop("TICK", "TICK: timer > 0");
                    }
                }
            }
        }

        private void arriveOrContinue() {
            if (requests.remove(floor)) {
                openDoor("TICK", "arrived at floor " + floor);
            } else if (floor == 0 || floor == FLOORS - 1 || !hasInDirection(state == State.MOVING_UP)) {
                // safety: no request ahead, re-decide
                State next = requests.isEmpty() ? State.IDLE : decideDirection();
                transition(next, "TICK", "TICK: re-evaluating at floor " + floor);
            } else {
                recordSelfLoop("TICK", "TICK: passing floor " + floor);
            }
        }

        private void openDoor(String input, String why) {
            doorTimer = DOOR_TICKS;
            transition(State.DOOR_OPEN, input, why);
        }

        /** SCAN / elevator algorithm: keep direction while requests exist ahead. */
        private State decideDirection() {
            boolean up = hasInDirection(true), down = hasInDirection(false);
            if (requests.contains(floor)) { requests.remove(floor); doorTimer = DOOR_TICKS; return State.DOOR_OPEN; }
            if (lastDirUp) {
                if (up) return State.MOVING_UP;
                if (down) return State.MOVING_DOWN;
            } else {
                if (down) return State.MOVING_DOWN;
                if (up) return State.MOVING_UP;
            }
            return State.IDLE;
        }

        private boolean hasInDirection(boolean up) {
            return up ? requests.higher(floor) != null : requests.lower(floor) != null;
        }

        private void recordSelfLoop(String input, String reason) {
            transition(state, input, reason);
        }

        private void transition(State next, String input, String reason) {
            if (next == State.MOVING_UP) lastDirUp = true;
            if (next == State.MOVING_DOWN) lastDirUp = false;
            State prev = state;
            addLog(prev + " --> " + next + "   (" + reason + ")");
            state = next;
            seq++;
            lastTransition = new Transition(seq, prev.name(), next.name(), input, floor);
            trace.addLast(lastTransition);
            while (trace.size() > 30) trace.removeFirst();
        }

        private void addLog(String s) {
            log.addFirst("#" + (++step) + " [floor " + floor + "] " + s);
            while (log.size() > 25) log.removeLast();
        }

        synchronized void reset() {
            state = State.IDLE; floor = 0; doorTimer = 0; lastDirUp = true;
            requests.clear(); log.clear(); trace.clear();
            lastTransition = null; step = 0; seq = 0;
            addLog("RESET");
        }

        private int computeTarget() {
            if (requests.isEmpty()) return -1;
            if (state == State.MOVING_UP) {
                Integer up = requests.higher(floor);
                if (up != null) return up;
                Integer dn = requests.lower(floor);
                return dn != null ? dn : -1;
            }
            if (state == State.MOVING_DOWN) {
                Integer dn = requests.lower(floor);
                if (dn != null) return dn;
                Integer up = requests.higher(floor);
                return up != null ? up : -1;
            }
            if (requests.contains(floor)) return floor;
            if (lastDirUp) {
                Integer up = requests.higher(floor);
                return up != null ? up : requests.lower(floor);
            }
            Integer dn = requests.lower(floor);
            return dn != null ? dn : requests.higher(floor);
        }

        synchronized String toJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"floor\":").append(floor)
              .append(",\"floors\":").append(FLOORS)
              .append(",\"state\":\"").append(state).append("\"")
              .append(",\"target\":").append(computeTarget())
              .append(",\"seq\":").append(seq)
              .append(",\"last\":").append(lastTransition == null ? "null" : lastTransition.toJson())
              .append(",\"requests\":").append(requests.toString())
              .append(",\"trace\":[");
            int i = 0;
            for (Transition t : trace) {
                if (i++ > 0) sb.append(",");
                sb.append(t.toJson());
            }
            sb.append("],\"log\":[");
            i = 0;
            for (String l : log) {
                if (i++ > 0) sb.append(",");
                sb.append("\"").append(l.replace("\\", "\\\\").replace("\"", "'")).append("\"");
            }
            return sb.append("]}").toString();
        }
    }

    // ---------------------------------------------------------------
    // HTTP server
    // ---------------------------------------------------------------
    static final ElevatorFSM fsm = new ElevatorFSM();

    public static void main(String[] args) throws Exception {
        // auto-tick the automaton once per second
        ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor();
        clock.scheduleAtFixedRate(fsm::tick, 1, 1, TimeUnit.SECONDS);

        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);

        server.createContext("/api/state", ex -> send(ex, 200, "application/json", fsm.toJson()));

        server.createContext("/api/request", ex -> {
            String q = ex.getRequestURI().getQuery();      // floor=3
            try {
                int f = Integer.parseInt(q.split("=")[1]);
                fsm.request(f);
                send(ex, 200, "application/json", fsm.toJson());
            } catch (Exception e) {
                send(ex, 400, "text/plain", "bad request");
            }
        });

        server.createContext("/api/reset", ex -> {
            fsm.reset();
            send(ex, 200, "application/json", fsm.toJson());
        });

        server.createContext("/", ex -> {
            String rawPath = ex.getRequestURI().getRawPath();
            String path = ex.getRequestURI().getPath();
            if (rawPath == null) rawPath = "";
            if (path == null) path = "/";

            if (rawPath.contains("..") || path.contains("..")) {
                send(ex, 403, "text/plain", "forbidden");
                return;
            }

            String rel = path.equals("/") ? "index.html" : path.replaceFirst("^/+", "");
            if (rel.isEmpty()) rel = "index.html";

            String lower = rel.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".java") || lower.endsWith(".class")) {
                send(ex, 403, "text/plain", "forbidden");
                return;
            }

            Path root = Path.of("").toAbsolutePath().normalize();
            Path p = root.resolve(rel).normalize();
            if (!p.startsWith(root) || !Files.exists(p) || Files.isDirectory(p)) {
                send(ex, 404, "text/plain", "not found");
                return;
            }

            sendBytes(ex, 200, contentType(lower), Files.readAllBytes(p));
        });

        server.start();
        System.out.println("Elevator FSM running at http://localhost:8080");
    }

    static String contentType(String lowerName) {
        if (lowerName.endsWith(".jpeg") || lowerName.endsWith(".jpg")) return "image/jpeg";
        if (lowerName.endsWith(".png")) return "image/png";
        if (lowerName.endsWith(".html")) return "text/html; charset=utf-8";
        if (lowerName.endsWith(".css")) return "text/css";
        if (lowerName.endsWith(".js")) return "application/javascript";
        return "application/octet-stream";
    }

    static void send(HttpExchange ex, int code, String type, String body) throws IOException {
        sendBytes(ex, code, type, body.getBytes(StandardCharsets.UTF_8));
    }

    static void sendBytes(HttpExchange ex, int code, String type, byte[] b) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }
}
