package ae2.processor;

import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.Plugin;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;

/** Check resolved fields, including those in local and anonymous classes that annotation processing skips. */
public final class GuiSyncCheck extends TreePathScanner<Void, Void> implements Plugin, TaskListener {
    private Trees trees;

    @Override
    public String getName() {
        return "GuiSyncCheck";
    }

    @Override
    public void init(JavacTask task, String... args) {
        trees = Trees.instance(task);
        task.addTaskListener(this);
    }

    @Override
    public void finished(TaskEvent event) {
        if (event.getKind() != TaskEvent.Kind.ANALYZE) return;
        var path = trees.getPath(event.getTypeElement());
        if (path != null) scan(path, null);
    }

    @Override
    public Void visitVariable(VariableTree variable, Void unused) {
        if (!variable.getModifiers().getAnnotations().isEmpty()) checkField(variable);
        return super.visitVariable(variable, unused);
    }

    private void checkField(VariableTree variable) {
        var field = trees.getElement(getCurrentPath());
        if (field == null || !field.getKind().isField() || !field.getModifiers().contains(Modifier.FINAL)) return;
        for (var annotation : field.getAnnotationMirrors()) {
            var name = ((TypeElement) annotation.getAnnotationType().asElement()).getQualifiedName();
            if (name.contentEquals("ae2.container.guisync.GuiSync")) {
                trees.printMessage(Diagnostic.Kind.ERROR,
                    "@GuiSync field " + field.getEnclosingElement() + "." + field.getSimpleName()
                        + " cannot be final because the client writes synchronized values",
                    variable, getCurrentPath().getCompilationUnit());
            }
        }
    }
}
