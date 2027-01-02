import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.TreeMap;

/** 只解析 Java 源码。按方法声明到右花括号的物理行数统计，计入内部类与构造器。 */
class MethodSizes {
    public static void main(String[] args) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var sources = files.getJavaFileObjectsFromStrings(Arrays.asList(args));
            var task = (JavacTask) compiler.getTask(null, files, null, null, null, sources);
            var positions = Trees.instance(task).getSourcePositions();
            for (CompilationUnitTree unit : task.parse()) {
                var lengths = new TreeMap<String, Long>();
                new TreeScanner<Void, Void>() {
                    @Override public Void visitMethod(MethodTree method, Void unused) {
                        if (method.getBody() == null) return null;
                        long start = unit.getLineMap().getLineNumber(positions.getStartPosition(unit, method));
                        long end = unit.getLineMap().getLineNumber(positions.getEndPosition(unit, method) - 1);
                        lengths.put(method.getName() + "@" + start, end - start + 1);
                        return super.visitMethod(method, unused);
                    }
                }.scan(unit, null);
                System.out.println(unit.getSourceFile().getName());
                lengths.entrySet().stream().sorted(Comparator.comparingLong(e -> -e.getValue())).limit(5)
                        .forEach(System.out::println);
                lengths.forEach((method, lines) -> {
                    if (method.startsWith("runLoop@")) System.out.println("coordinator=" + lines);
                });
            }
        }
    }
}
