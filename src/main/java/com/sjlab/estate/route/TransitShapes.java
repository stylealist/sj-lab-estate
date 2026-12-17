package com.sjlab.estate.route;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 대중교통 탄 구간의 실제 모양(2026-12-17 사용자 요청: "실제 도로와 지하철 노선 경로로").
 *
 * <p>서울 환승경로는 타는 곳 · 내리는 곳 좌표만 주고 그 사이 모양을 주지 않는다. 그래서
 * <ul>
 *   <li><b>지하철</b>: OpenStreetMap 의 수도권 전철 선로를 미리 받아 둔 {@code transit/subway-lines.json}
 *       (노선 24개, 317KB. 만드는 스크립트 {@code tools/build-subway-lines.py})에서 두 역 사이를
 *       선로를 따라 가장 짧게 잇는다. 실행 중에 밖을 부르지 않는다.</li>
 *   <li><b>버스</b>: 그 노선의 전체 길(서울시 노선정보조회)에서 타는 정류장 → 내리는 정류장 부분을
 *       잘라 낸다({@link #cutAlong}). 길을 받아 오는 일은 {@code RouteService} 가 한다.</li>
 * </ul>
 * 어느 쪽도 못 찾으면 {@code null} — 화면이 곧은 선으로 잇는다.
 */
@Component
public class TransitShapes {

    private static final Logger log = LoggerFactory.getLogger(TransitShapes.class);
    /** 역 좌표에서 선로까지 이만큼까지 붙인다(깊은 역 · 환승역은 역 좌표가 선로에서 떨어져 있다). */
    static final double RAIL_SNAP_M = 600;
    /** 정류장 좌표에서 버스 길까지. */
    static final double BUS_SNAP_M = 250;

    private final List<Line> lines;

    public TransitShapes() {
        this(TransitShapes.class.getResourceAsStream("/transit/subway-lines.json"));
    }

    TransitShapes(InputStream source) {
        List<Line> loaded = new ArrayList<>();
        if (source == null) {
            log.warn("지하철 선로 자료(transit/subway-lines.json)가 없어 지하철은 곧은 선으로 그립니다.");
        } else {
            try (InputStream in = source) {
                JsonNode root = new ObjectMapper().readTree(in);
                for (JsonNode node : root.path("lines")) {
                    List<String> aliases = new ArrayList<>();
                    aliases.add(norm(node.path("line").asText()));
                    for (JsonNode a : node.path("aliases")) aliases.add(norm(a.asText()));
                    List<double[]> ways = new ArrayList<>();
                    for (JsonNode w : node.path("ways")) {
                        double[] flat = new double[w.size()];
                        for (int i = 0; i < w.size(); i++) flat[i] = w.get(i).asDouble();
                        ways.add(flat);
                    }
                    loaded.add(new Line(node.path("line").asText(), aliases, ways));
                }
                log.info("지하철 선로 {}개 노선을 읽었습니다.", loaded.size());
            } catch (IOException e) {
                log.warn("지하철 선로 자료를 읽지 못했습니다: {}", e.getClass().getSimpleName());
            }
        }
        this.lines = loaded;
    }

    /** 이름의 빈칸 · 가운뎃점 · 줄표 · 괄호를 뺀다("수인·분당선" = "수인분당선"). */
    static String norm(String name) {
        return name == null ? "" : name.replaceAll("[\\s·ㆍ\\-()]", "").toUpperCase();
    }

    /**
     * 지하철 두 역 사이 선로. 노선 이름이 맞는 선로에서 먼저 찾고, 없으면 두 역 가까이 지나는 아무
     * 선로에서 찾는다(원천 이름과 자료 이름이 다를 때 — "분당선" 과 "수인·분당선" 같은 것).
     */
    public List<double[]> subway(String routeNm, double[] from, double[] to) {
        String key = norm(routeNm);
        List<Line> named = new ArrayList<>();
        for (Line line : lines) {
            if (!key.isEmpty() && line.aliases().contains(key)) named.add(line);
        }
        List<double[]> found = best(named, from, to);
        if (found == null) found = best(lines, from, to);
        return found;
    }

    private List<double[]> best(List<Line> candidates, double[] from, double[] to) {
        Shape best = null;
        for (Line line : candidates) {
            Shape shape = line.graph().path(from, to);
            if (shape != null && (best == null || shape.cost() < best.cost())) best = shape;
        }
        if (best == null) return null;
        // 곧은 거리에 비해 터무니없이 돌아가면 잘못 붙은 것이다
        if (best.length() > meters(from, to) * 3 + 3000) return null;
        List<double[]> points = new ArrayList<>();
        points.add(from);
        points.addAll(best.points());
        points.add(to);
        return points;
    }

    /**
     * 노선 전체 길에서 {@code from} 가까이 → {@code to} 가까이 부분을 진행 방향대로 잘라 낸다.
     * 버스 노선은 갔다 오는 길이 한 줄이라 출발 정류장 가까이를 두 번(가는 길 · 오는 길) 지난다.
     * 그래서 가까운 곳마다 앞으로 걸어가 보고 가장 짧게 닿는 쪽을 고른다. 끝에서 처음으로
     * 넘어가는 것(순환 노선)도 받는다.
     */
    static List<double[]> cutAlong(List<double[]> line, double[] from, double[] to, double snapM) {
        int n = line.size();
        if (n < 2) return null;
        double[] distFrom = new double[n];
        double[] distTo = new double[n];
        for (int i = 0; i < n; i++) {
            distFrom[i] = meters(line.get(i), from);
            distTo[i] = meters(line.get(i), to);
        }
        // 출발 후보: 붙을 수 있는 거리 안의 가장 가까운 곳들(이웃보다 가까운 점)
        List<Integer> starts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (distFrom[i] > snapM) continue;
            boolean local = (i == 0 || distFrom[i] <= distFrom[i - 1]) && (i == n - 1 || distFrom[i] <= distFrom[i + 1]);
            if (local) starts.add(i);
        }
        double bestCost = Double.MAX_VALUE;
        int bestStart = -1;
        int bestEnd = -1;
        for (int s : starts) {
            double walked = 0;
            for (int step = 1; step < n; step++) {
                int prev = (s + step - 1) % n;
                int cur = (s + step) % n;
                walked += meters(line.get(prev), line.get(cur));
                if (walked + distFrom[s] > bestCost) break;
                if (distTo[cur] <= snapM) {
                    double cost = walked + 2 * (distFrom[s] + distTo[cur]);
                    if (cost < bestCost) {
                        bestCost = cost;
                        bestStart = s;
                        bestEnd = cur;
                    }
                }
            }
        }
        if (bestStart < 0) return null;
        List<double[]> points = new ArrayList<>();
        points.add(from);
        for (int i = bestStart; ; i = (i + 1) % n) {
            points.add(line.get(i));
            if (i == bestEnd) break;
        }
        points.add(to);
        double length = 0;
        for (int i = 1; i < points.size(); i++) length += meters(points.get(i - 1), points.get(i));
        if (length > meters(from, to) * 4 + 2000) return null;
        return points;
    }

    /** 두 점 사이 거리(m). 수도권 안의 짧은 거리라 평면으로 어림한다. */
    static double meters(double[] a, double[] b) {
        double x = (b[0] - a[0]) * 111320 * Math.cos(Math.toRadians((a[1] + b[1]) / 2));
        double y = (b[1] - a[1]) * 110540;
        return Math.sqrt(x * x + y * y);
    }

    private record Shape(List<double[]> points, double length, double cost) {}

    /** 노선 하나. 선로 그래프는 처음 쓸 때 만든다. */
    private static final class Line {
        private final String name;
        private final List<String> aliases;
        private final List<double[]> ways;
        private Graph graph;

        Line(String name, List<String> aliases, List<double[]> ways) {
            this.name = name;
            this.aliases = aliases;
            this.ways = ways;
        }

        List<String> aliases() {
            return aliases;
        }

        synchronized Graph graph() {
            if (graph == null) graph = new Graph(ways);
            return graph;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** 선로 조각들을 이은 그래프 — 같은 좌표는 같은 점(갈라지는 곳 · 이어지는 곳)이다. */
    private static final class Graph {
        private final double[] lon;
        private final double[] lat;
        private final int[][] next;
        private final double[][] weight;

        Graph(List<double[]> ways) {
            Map<String, Integer> index = new HashMap<>();
            List<double[]> nodes = new ArrayList<>();
            List<List<int[]>> edges = new ArrayList<>();
            for (double[] w : ways) {
                int prev = -1;
                for (int i = 0; i + 1 < w.length; i += 2) {
                    String k = w[i] + "," + w[i + 1];
                    Integer id = index.get(k);
                    if (id == null) {
                        id = nodes.size();
                        index.put(k, id);
                        nodes.add(new double[] {w[i], w[i + 1]});
                        edges.add(new ArrayList<>());
                    }
                    if (prev >= 0 && prev != id) {
                        edges.get(prev).add(new int[] {id});
                        edges.get(id).add(new int[] {prev});
                    }
                    prev = id;
                }
            }
            int n = nodes.size();
            lon = new double[n];
            lat = new double[n];
            next = new int[n][];
            weight = new double[n][];
            for (int i = 0; i < n; i++) {
                lon[i] = nodes.get(i)[0];
                lat[i] = nodes.get(i)[1];
            }
            for (int i = 0; i < n; i++) {
                List<int[]> list = edges.get(i);
                next[i] = new int[list.size()];
                weight[i] = new double[list.size()];
                for (int j = 0; j < list.size(); j++) {
                    int t = list.get(j)[0];
                    next[i][j] = t;
                    weight[i][j] = meters(nodes.get(i), nodes.get(t));
                }
            }
        }

        /**
         * 두 역 사이 가장 짧은 선로 길. 역은 <b>선분</b>에 붙인다 — 선로를 단순하게 만들어 곧은 구간은
         * 점이 1km 넘게 떨어져 있다(강남 앞뒤가 그랬다). 역에서 선로까지 붙는 거리에는 벌점을 준다.
         */
        Shape path(double[] from, double[] to) {
            int n = lon.length;
            double[] dist = new double[n];
            int[] prev = new int[n];
            double[][] startAt = new double[n][];
            Arrays.fill(dist, Double.MAX_VALUE);
            Arrays.fill(prev, -1);
            PriorityQueue<double[]> queue = new PriorityQueue<>((x, y) -> Double.compare(x[0], y[0]));
            List<double[]> ends = new ArrayList<>(); // {u, v, t, snap, length, qx, qy}
            Shape direct = null;
            for (int u = 0; u < n; u++) {
                for (int j = 0; j < next[u].length; j++) {
                    int v = next[u][j];
                    if (v < u) continue;
                    double len = weight[u][j];
                    double[] pf = project(u, v, from);
                    double[] pt = project(u, v, to);
                    if (pf[3] <= RAIL_SNAP_M) {
                        relax(u, 3 * pf[3] + pf[2] * len, new double[] {pf[0], pf[1]}, dist, prev, startAt, queue);
                        relax(v, 3 * pf[3] + (1 - pf[2]) * len, new double[] {pf[0], pf[1]}, dist, prev, startAt, queue);
                    }
                    if (pt[3] <= RAIL_SNAP_M) {
                        ends.add(new double[] {u, v, pt[2], pt[3], len, pt[0], pt[1]});
                    }
                    if (pf[3] <= RAIL_SNAP_M && pt[3] <= RAIL_SNAP_M) {
                        double cost = 3 * (pf[3] + pt[3]) + Math.abs(pf[2] - pt[2]) * len;
                        if (direct == null || cost < direct.cost()) {
                            List<double[]> pts = new ArrayList<>();
                            pts.add(new double[] {pf[0], pf[1]});
                            pts.add(new double[] {pt[0], pt[1]});
                            direct = new Shape(pts, Math.abs(pf[2] - pt[2]) * len, cost);
                        }
                    }
                }
            }
            if (ends.isEmpty() || queue.isEmpty()) return direct;
            while (!queue.isEmpty()) {
                double[] top = queue.poll();
                int u = (int) top[1];
                if (top[0] > dist[u]) continue;
                for (int j = 0; j < next[u].length; j++) {
                    int v = next[u][j];
                    double d = dist[u] + weight[u][j];
                    if (d < dist[v]) {
                        dist[v] = d;
                        prev[v] = u;
                        startAt[v] = null;
                        queue.add(new double[] {d, v});
                    }
                }
            }
            double bestCost = direct == null ? Double.MAX_VALUE : direct.cost();
            int bestNode = -1;
            double[] bestEnd = null;
            for (double[] e : ends) {
                int u = (int) e[0];
                int v = (int) e[1];
                double viaU = dist[u] == Double.MAX_VALUE ? Double.MAX_VALUE : dist[u] + e[2] * e[4] + 3 * e[3];
                double viaV = dist[v] == Double.MAX_VALUE ? Double.MAX_VALUE : dist[v] + (1 - e[2]) * e[4] + 3 * e[3];
                if (viaU < bestCost) {
                    bestCost = viaU;
                    bestNode = u;
                    bestEnd = new double[] {e[5], e[6]};
                }
                if (viaV < bestCost) {
                    bestCost = viaV;
                    bestNode = v;
                    bestEnd = new double[] {e[5], e[6]};
                }
            }
            if (bestNode < 0) return direct;
            List<double[]> points = new ArrayList<>();
            points.add(bestEnd);
            int v = bestNode;
            double[] start = null;
            while (v >= 0) {
                points.add(new double[] {lon[v], lat[v]});
                if (prev[v] < 0) start = startAt[v];
                v = prev[v];
            }
            if (start != null) points.add(start);
            Collections.reverse(points);
            double length = 0;
            for (int i = 1; i < points.size(); i++) length += meters(points.get(i - 1), points.get(i));
            return new Shape(points, length, bestCost);
        }

        private static void relax(int node, double d, double[] at, double[] dist, int[] prev, double[][] startAt,
                PriorityQueue<double[]> queue) {
            if (d < dist[node]) {
                dist[node] = d;
                prev[node] = -1;
                startAt[node] = at;
                queue.add(new double[] {d, node});
            }
        }

        /** 선분 u-v 위에서 p 에 가장 가까운 곳: {경도, 위도, 비율 t, 거리 m}. */
        private double[] project(int u, int v, double[] p) {
            double kx = 111320 * Math.cos(Math.toRadians(p[1]));
            double ky = 110540;
            double ax = lon[u] * kx, ay = lat[u] * ky, bx = lon[v] * kx, by = lat[v] * ky;
            double px = p[0] * kx, py = p[1] * ky;
            double dx = bx - ax, dy = by - ay;
            double len2 = dx * dx + dy * dy;
            double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / len2));
            double qx = ax + t * dx, qy = ay + t * dy;
            return new double[] {qx / kx, qy / ky, t, Math.hypot(px - qx, py - qy)};
        }
    }
}
