import com.sun.jdi.*;
import com.sun.jdi.event.*;
import com.sun.jdi.request.*;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public class Server {
  static final Semaphore SLOTS = new Semaphore(2);

  public static void main(String[] a) throws Exception {
    int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
    HttpServer s = HttpServer.create(new InetSocketAddress(port), 0);
    s.createContext("/", x -> {
      byte[] out; String type = "application/json";
      if (x.getRequestMethod().equals("POST")) {
        String[] req = new String(x.getRequestBody().readNBytes(20000), "UTF-8").split("\u0000", 2);
        String code = req[0], input = req.length > 1 ? req[1] : "";
        if (!SLOTS.tryAcquire()) out = json(Map.of("error", "Server busy, try again.")).getBytes("UTF-8");
        else try { out = json(trace(code, input)).getBytes("UTF-8"); }
          catch (Throwable e) { out = json(Map.of("error", String.valueOf(e.getMessage()))).getBytes("UTF-8"); }
          finally { SLOTS.release(); }
      } else { out = Files.readAllBytes(Path.of("index.html")); type = "text/html"; }
      x.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
      x.sendResponseHeaders(200, out.length);
      x.getResponseBody().write(out); x.close();
    });
    s.setExecutor(Executors.newFixedThreadPool(4));
    s.start();
    System.out.println("AlgoTrace running on http://localhost:" + port);
  }

  static Map<String,Object> trace(String code, String input) throws Exception {
    Path dir = Files.createTempDirectory("trace");
    code = code.replaceAll("(?m)^\\s*package\\s+[\\w.]+\\s*;", "");
    var m = java.util.regex.Pattern.compile("public\\s+(?:final\\s+)?class\\s+(\\w+)").matcher(code);
    boolean found = m.find();
    if (!found) { m = java.util.regex.Pattern.compile("class\\s+(\\w+)").matcher(code); found = m.find(); }
    String name = found ? m.group(1) : "Main";
    Files.writeString(dir.resolve(name + ".java"), code);
    Process javac = new ProcessBuilder("javac", "-g", name + ".java").directory(dir.toFile()).redirectErrorStream(true).start();
    String errors = new String(javac.getInputStream().readAllBytes());
    if (javac.waitFor() != 0) return Map.of("error", errors);
    var con = Bootstrap.virtualMachineManager().defaultConnector();
    var args = con.defaultArguments();
    args.get("main").setValue(name);
    args.get("options").setValue("-Xmx64m -cp " + dir);
    VirtualMachine vm = con.launch(args);
    Process p = vm.process();
    try (var in = p.getOutputStream()) { in.write(input.getBytes("UTF-8")); }
    StringBuffer output = new StringBuffer();
    for (InputStream in : List.of(p.getInputStream(), p.getErrorStream()))
      new Thread(() -> { try { int c; while ((c = in.read()) >= 0) if (output.length() < 4000) output.append((char) c); } catch (IOException e) {} }).start();
    List<Object> steps = new ArrayList<>();
    String note = "";
    try {
      var prep = vm.eventRequestManager().createClassPrepareRequest();
      prep.addClassFilter(name); prep.enable();
      long end = System.currentTimeMillis() + 30000;
      loop: while (true) {
        if (System.currentTimeMillis() > end) { note = "Stopped: time limit reached."; break; }
        EventSet set = vm.eventQueue().remove(500);
        if (set == null) continue;
        for (Event e : set) {
          if (e instanceof VMDisconnectEvent || e instanceof VMDeathEvent) break loop;
          if (e instanceof ClassPrepareEvent c) {
            var step = vm.eventRequestManager().createStepRequest(c.thread(), StepRequest.STEP_LINE, StepRequest.STEP_INTO);
            for (String f : new String[]{"java.*", "javax.*", "jdk.*", "sun.*", "com.sun.*"}) step.addClassExclusionFilter(f);
            step.enable();
          }
          if (e instanceof StepEvent st) {
            steps.add(snapshot(st.thread()));
            if (steps.size() >= 500) { note = "Stopped after 500 steps. Check for an infinite loop."; break loop; }
          }
        }
        set.resume();
      }
    } finally { p.destroyForcibly(); p.waitFor(); }
    try (var files = Files.list(dir)) { for (Path f : files.toList()) Files.delete(f); }
    Files.delete(dir);
    return Map.of("steps", steps, "output", output.toString(), "note", note);
  }

  static Map<String,Object> snapshot(ThreadReference t) throws Exception {
    Map<String,Object> heap = new LinkedHashMap<>();
    List<Object> stack = new ArrayList<>();
    for (StackFrame f : t.frames()) {
      // values must be read from a fresh frame list
      Map<String,Object> vars = new LinkedHashMap<>();
      try { for (var en : f.getValues(f.visibleVariables()).entrySet()) vars.put(en.getKey().name(), value(en.getValue(), heap, 0)); }
      catch (AbsentInformationException e) {}
      ObjectReference self = f.thisObject();
      if (self != null) vars.put("this", value(self, heap, 0));
      stack.add(Map.of("method", f.location().method().name(), "line", f.location().lineNumber(), "vars", vars));
    }
    var main = t.virtualMachine().classesByName(t.frame(t.frameCount() - 1).location().declaringType().name());
    if (!main.isEmpty()) {
      Map<String,Object> st = new LinkedHashMap<>();
      for (Field f : main.get(0).fields()) if (f.isStatic() && !f.isSynthetic()) st.put(f.name(), value(main.get(0).getValue(f), heap, 0));
      if (!st.isEmpty()) stack.add(Map.of("method", "static", "line", 0, "vars", st));
    }
    return Map.of("line", t.frame(0).location().lineNumber(), "stack", stack, "heap", heap);
  }

  static Object value(Value v, Map<String,Object> heap, int depth) {
    if (v == null) return null;
    if (v instanceof PrimitiveValue) return v.toString();
    if (v instanceof StringReference s) return "\"" + s.value() + "\"";
    ObjectReference o = (ObjectReference) v;
    if (o.referenceType().name().matches("java\\.lang\\.(Integer|Long|Double|Character|Boolean)")) return text(o);
    String id = "@" + o.uniqueID();
    if (!heap.containsKey(id) && heap.size() < 60 && depth < 40) {
      Map<String,Object> fields = new LinkedHashMap<>();
      String type = o.referenceType().name();
      heap.put(id, Map.of("type", type, "fields", fields));
      if (o instanceof ArrayReference arr) {
        for (int i = 0; i < Math.min(arr.length(), 30); i++) fields.put("[" + i + "]", value(arr.getValue(i), heap, depth + 1));
      } else if (type.startsWith("java.")) {
        library(o, type, fields, heap, depth);
      } else {
        for (Field f : o.referenceType().allFields()) if (!f.isStatic()) fields.put(f.name(), value(o.getValue(f), heap, depth + 1));
      }
    }
    return Map.of("ref", id);
  }

  static Value get(ObjectReference o, String name) {
    Field f = o.referenceType().fieldByName(name);
    return f == null ? null : o.getValue(f);
  }

  static int num(ObjectReference o, String name) { return ((IntegerValue) get(o, name)).value(); }

  // Reads the internals of common collections, without running any code in the traced program.
  static void library(ObjectReference o, String type, Map<String,Object> out, Map<String,Object> heap, int d) {
    String n = type.substring(type.lastIndexOf('.') + 1);
    List<Value> items = new ArrayList<>();
    switch (n) {
      case "ArrayList", "Vector", "Stack", "PriorityQueue" -> {
        var arr = (ArrayReference) get(o, n.equals("ArrayList") ? "elementData" : n.equals("PriorityQueue") ? "queue" : "elementData");
        int size = num(o, n.equals("ArrayList") || n.equals("PriorityQueue") ? "size" : "elementCount");
        for (int i = 0; i < Math.min(size, 30); i++) items.add(arr.getValue(i));
      }
      case "ArrayDeque" -> {
        var arr = (ArrayReference) get(o, "elements");
        for (int i = num(o, "head"), k = 0; i != num(o, "tail") && k < 30; i = (i + 1) % arr.length(), k++) items.add(arr.getValue(i));
      }
      case "LinkedList" -> {
        for (var x = (ObjectReference) get(o, "first"); x != null && items.size() < 30; x = (ObjectReference) get(x, "next")) items.add(get(x, "item"));
      }
      case "HashMap", "LinkedHashMap" -> {
        var table = (ArrayReference) get(o, "table");
        for (int i = 0; table != null && i < table.length(); i++)
          for (var x = (ObjectReference) table.getValue(i); x != null && out.size() < 30; x = (ObjectReference) get(x, "next"))
            out.put(text(get(x, "key")), value(get(x, "value"), heap, d + 1));
        return;
      }
      case "HashSet", "LinkedHashSet" -> {
        Map<String,Object> m = new LinkedHashMap<>();
        library((ObjectReference) get(o, "map"), "java.util.HashMap", m, heap, d);
        for (String k : m.keySet()) out.put(k, "present");
        return;
      }
      case "TreeMap" -> { tree((ObjectReference) get(o, "root"), out, heap, d); return; }
      case "TreeSet" -> {
        Map<String,Object> m = new LinkedHashMap<>();
        library((ObjectReference) get(o, "m"), "java.util.TreeMap", m, new LinkedHashMap<>(), d);
        for (String k : m.keySet()) out.put(k, "present");
        return;
      }
      case "StringBuilder", "StringBuffer" -> {
        var bytes = (ArrayReference) get(o, "value");
        var b = new StringBuilder();
        for (int i = 0; i < num(o, "count") && i < 100; i++) b.append((char) (((ByteValue) bytes.getValue(i)).value() & 255));
        out.put("text", b.toString());
        return;
      }
      case "Integer", "Long", "Double", "Character", "Boolean" -> { out.put("value", text(get(o, "value"))); return; }
      default -> { return; }
    }
    for (int i = 0; i < items.size(); i++) out.put("[" + i + "]", value(items.get(i), heap, d + 1));
  }

  static void tree(ObjectReference e, Map<String,Object> out, Map<String,Object> heap, int d) {
    if (e == null || out.size() >= 30) return;
    tree((ObjectReference) get(e, "left"), out, heap, d);
    out.put(text(get(e, "key")), value(get(e, "value"), heap, d + 1));
    tree((ObjectReference) get(e, "right"), out, heap, d);
  }

  static String text(Value v) {
    if (v == null) return "null";
    if (v instanceof StringReference s) return s.value();
    if (v instanceof ObjectReference o) {
      Value inner = get(o, "value");
      return inner instanceof PrimitiveValue ? inner.toString() : "@" + o.uniqueID();
    }
    return v.toString();
  }

  static String json(Object o) {
    if (o == null) return "null";
    if (o instanceof Number) return o.toString();
    if (o instanceof Map<?,?> m) {
      var j = new StringJoiner(",", "{", "}");
      m.forEach((k, v) -> j.add(json(k.toString()) + ":" + json(v)));
      return j.toString();
    }
    if (o instanceof List<?> l) {
      var j = new StringJoiner(",", "[", "]");
      l.forEach(v -> j.add(json(v)));
      return j.toString();
    }
    var b = new StringBuilder("\"");
    for (char c : o.toString().toCharArray())
      if (c == '"' || c == '\\') b.append('\\').append(c);
      else if (c < 32) b.append(String.format("\\u%04x", (int) c));
      else b.append(c);
    return b.append('"').toString();
  }
}
