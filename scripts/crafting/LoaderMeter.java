import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.security.ProtectionDomain;
import java.util.Set;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/** Optional Java 25 diagnostic agent for Foundation. Nested loader calls charge only their own CPU. */
public final class LoaderMeter implements ClassFileTransformer {
    private static final String LOADER = "top/outlands/foundation/boot/ActualClassLoader";
    private static final Set<String> METHODS = Set.of("findClass", "runTransformers", "runExplicitTransformers");
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final ThreadLocal<Load> ACTIVE = new ThreadLocal<>();

    @Name("probe.Loader")
    @StackTrace(false)
    public static final class Load extends Event {
        public String kind;
        @Timespan public long cpu;
        private transient Load previous;
        private transient long nested;
    }

    public static void begin(String kind) {
        var load = new Load();
        load.kind = kind;
        load.previous = ACTIVE.get();
        ACTIVE.set(load);
        load.begin();
        load.cpu = THREADS.getCurrentThreadCpuTime();
    }

    public static void end() {
        var load = ACTIVE.get();
        long total = THREADS.getCurrentThreadCpuTime() - load.cpu;
        load.end();
        ACTIVE.set(load.previous);
        if (load.previous != null) load.previous.nested += total;
        load.cpu = total - load.nested;
        load.commit();
    }

    public static void premain(String args, Instrumentation instrumentation) {
        if (!THREADS.isCurrentThreadCpuTimeSupported() || !THREADS.isThreadCpuTimeEnabled())
            throw new IllegalStateException("Thread CPU clock unavailable");
        begin("init");
        end();
        instrumentation.addTransformer(new LoaderMeter());
    }

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
        if (!LOADER.equals(name)) return null;
        var format = ClassFile.of();
        return format.transformClass(format.parse(bytes), (builder, element) -> {
            if (element instanceof MethodModel method && METHODS.contains(method.methodName().stringValue())) {
                var timing = new Timing(method.methodName().stringValue());
                builder.transformMethod(method, MethodTransform.transformingCode(timing));
            } else {
                builder.with(element);
            }
        });
    }

    /** Close the measurement on all returns and on exceptions escaping the original handlers. */
    private static final class Timing implements CodeTransform {
        private static final ClassDesc METER = LoaderMeter.class.describeConstable().orElseThrow();
        private static final MethodTypeDesc BEGIN = MethodTypeDesc.ofDescriptor("(Ljava/lang/String;)V");
        private static final MethodTypeDesc END = MethodTypeDesc.ofDescriptor("()V");
        private final String kind;
        private Label start;

        Timing(String kind) { this.kind = kind; }

        @Override public void atStart(CodeBuilder code) {
            code.ldc(kind).invokestatic(METER, "begin", BEGIN);
            start = code.newBoundLabel();
        }

        @Override public void accept(CodeBuilder code, CodeElement element) {
            if (element instanceof ReturnInstruction) code.invokestatic(METER, "end", END);
            code.with(element);
        }

        @Override public void atEnd(CodeBuilder code) {
            var handler = code.newBoundLabel();
            code.invokestatic(METER, "end", END).athrow().exceptionCatchAll(start, handler, handler);
        }
    }
}
