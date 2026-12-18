import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.stage.Stage;

import qupath.ext.classdistribution.ui.ClassDistributionDialog;
import qupath.ext.classdistribution.ui.DetectionTrainingDialog;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServerProvider;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;
import qupath.lib.projects.Projects;
import qupath.lib.roi.ROIs;

/**
 * Real-QuPath scenario: switching project while a Class Distribution window is still reading
 * the old project, and closing a window during a read.
 *
 * <p>Project A has slow images (each read of saved data sleeps), project B fast ones. For each
 * of the two windows: open it on A, switch QuPath to B while A is being read, and wait for the
 * window to go idle; its cache must then hold B's images and none of A's. Then open the window
 * on A again and close it during the read; the read must stop.
 *
 * <p>args: outputDir (created; two small projects are written under it)
 */
public final class ClassDistributionProjectSwitchScenario {

    private static int failures = 0;

    private static final AtomicInteger SLOW_READS = new AtomicInteger();

    private static void check(boolean condition, String what) {
        System.out.println((condition ? "[PASS] " : "[FAIL] ") + what);
        if (!condition) failures++;
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        Files.createDirectories(out);
        startFx();
        QuPathGUI qupath = onFx(QuPathGUI::createHiddenInstance);

        Project<BufferedImage> a = slow(build(out, "A", "Alpha", 8), 400);
        Project<BufferedImage> b = build(out, "B", "Beta", 2);

        for (Class<?> window : new Class<?>[] {ClassDistributionDialog.class, DetectionTrainingDialog.class}) {
            String name = window.getSimpleName();

            // Switch project during the read of A.
            onFx(() -> {
                qupath.setProject(a);
                return null;
            });
            show(window, qupath);
            Object dialog = waitForInstance(window);
            Thread.sleep(900);
            check(polling(dialog), name + ": still reading project A when the project is switched");
            onFx(() -> {
                qupath.setProject(b);
                return null;
            });
            boolean idle = waitIdle(dialog);
            var names = cachedNames(dialog);
            check(idle, name + ": the window went idle after the switch");
            check(names.equals(new TreeSet<>(List.of("B1", "B2"))),
                    name + ": after the switch the cache holds project B's images and none of A's " + names);

            onFx(() -> {
                ((Stage) field(dialog, "stage")).close();
                return null;
            });
            Thread.sleep(500);

            // Close the window during a read of A.
            onFx(() -> {
                qupath.setProject(a);
                return null;
            });
            show(window, qupath);
            Object second = waitForInstance(window);
            Thread.sleep(900);
            check(polling(second), name + ": reading project A when the window is closed");
            onFx(() -> {
                ((Stage) field(second, "stage")).close();
                return null;
            });
            Thread.sleep(600);
            int atClose = SLOW_READS.get();
            Thread.sleep(2500);
            int later = SLOW_READS.get();
            check(later - atClose <= 1, name + ": the read stops when the window closes ("
                    + (later - atClose) + " more image(s) read in the next 2.5 s)");
            // Let a read that was not stopped run out before the next window is tested.
            Thread.sleep(4000);
        }

        System.out.println();
        System.out.println(failures == 0 ? "SCENARIO PASSED" : "SCENARIO FAILED (" + failures + ")");
        Platform.exit();
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void show(Class<?> window, QuPathGUI qupath) throws Exception {
        Method show = window.getMethod("showDialog", QuPathGUI.class);
        onFx(() -> {
            show.invoke(null, qupath);
            return null;
        });
    }

    private static Object waitForInstance(Class<?> window) throws Exception {
        Field f = window.getDeclaredField("INSTANCE");
        f.setAccessible(true);
        long end = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < end) {
            Object instance = onFx(() -> f.get(null));
            if (instance != null) return instance;
            Thread.sleep(100);
        }
        throw new IllegalStateException("The window did not open: " + window.getSimpleName());
    }

    private static boolean polling(Object dialog) throws Exception {
        return onFx(() -> ((BooleanProperty) field(dialog, "pollInProgress")).get());
    }

    /** Wait until the window has not been polling for 2 s in a row. */
    private static boolean waitIdle(Object dialog) throws Exception {
        long end = System.currentTimeMillis() + 60_000;
        long idleSince = -1;
        while (System.currentTimeMillis() < end) {
            if (polling(dialog)) {
                idleSince = -1;
            } else if (idleSince < 0) {
                idleSince = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - idleSince > 2000) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    private static TreeSet<String> cachedNames(Object dialog) throws Exception {
        Object cache = field(dialog, "cache");
        Map<?, ?> rows = (Map<?, ?>) field(cache, "rows");
        var names = new TreeSet<String>();
        for (Object key : rows.keySet()) {
            names.add(((ProjectImageEntry<?>) key).getImageName());
        }
        return names;
    }

    // ------------------------------------------------------------ projects

    private static Project<BufferedImage> build(Path out, String prefix, String className, int count)
            throws Exception {
        Path imagesDir = Files.createDirectories(out.resolve("images" + prefix));
        Path projectDir = Files.createDirectories(out.resolve("project" + prefix));
        Project<BufferedImage> project = Projects.createProject(projectDir.toFile(), BufferedImage.class);
        for (int i = 1; i <= count; i++) {
            File f = imagesDir.resolve(prefix + i + ".tif").toFile();
            ImageIO.write(new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB), "tif", f);
            var support = ImageServerProvider.getPreferredUriImageSupport(BufferedImage.class, f.getAbsolutePath());
            var entry = project.addImage(support.getBuilders().get(0));
            entry.setImageName(prefix + i);
            ImageData<BufferedImage> data = entry.readImageData();
            data.setImageType(ImageData.ImageType.BRIGHTFIELD_H_E);
            data.getHierarchy().addObject(PathObjects.createAnnotationObject(
                    ROIs.createRectangleROI(10, 10, 50, 50, null), PathClass.fromString(className)));
            data.getHierarchy().addObject(PathObjects.createDetectionObject(
                    ROIs.createRectangleROI(20, 20, 5, 5, null)));
            entry.saveImageData(data);
            data.close();
        }
        project.syncChanges();
        return project;
    }

    /** The project, with entries whose readImageData() and readHierarchy() sleep first. */
    @SuppressWarnings("unchecked")
    private static Project<BufferedImage> slow(Project<BufferedImage> real, long millis) {
        List<ProjectImageEntry<BufferedImage>> wrapped = new ArrayList<>();
        for (var entry : real.getImageList()) {
            InvocationHandler handler = (proxy, method, methodArgs) -> {
                if ("readImageData".equals(method.getName()) || "readHierarchy".equals(method.getName())) {
                    SLOW_READS.incrementAndGet();
                    // A real read does not stop when its thread is interrupted, so neither does this one
                    long end = System.currentTimeMillis() + millis;
                    boolean interrupted = false;
                    while (System.currentTimeMillis() < end) {
                        try {
                            Thread.sleep(Math.max(1, end - System.currentTimeMillis()));
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                    if (interrupted) Thread.currentThread().interrupt();
                }
                if ("equals".equals(method.getName())) return proxy == methodArgs[0];
                if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                return call(method, entry, methodArgs);
            };
            wrapped.add((ProjectImageEntry<BufferedImage>) Proxy.newProxyInstance(
                    ProjectImageEntry.class.getClassLoader(), new Class<?>[] {ProjectImageEntry.class}, handler));
        }
        InvocationHandler handler = (proxy, method, methodArgs) -> {
            if ("getImageList".equals(method.getName())) return List.copyOf(wrapped);
            if ("getEntry".equals(method.getName())) {
                Object found = call(method, real, methodArgs);
                int i = real.getImageList().indexOf(found);
                return i < 0 ? null : wrapped.get(i);
            }
            if ("equals".equals(method.getName())) return proxy == methodArgs[0];
            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
            return call(method, real, methodArgs);
        };
        return (Project<BufferedImage>) Proxy.newProxyInstance(
                Project.class.getClassLoader(), new Class<?>[] {Project.class}, handler);
    }

    private static Object call(Method method, Object target, Object[] methodArgs) throws Throwable {
        try {
            return method.invoke(target, methodArgs);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    // ------------------------------------------------------------ plumbing

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void startFx() throws Exception {
        CountDownLatch up = new CountDownLatch(1);
        try {
            Platform.startup(up::countDown);
        } catch (IllegalStateException alreadyRunning) {
            up.countDown();
        }
        if (!up.await(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("JavaFX did not start");
        }
        Platform.setImplicitExit(false);
    }

    private static <T> T onFx(Callable<T> work) throws Exception {
        FutureTask<T> task = new FutureTask<>(work);
        Platform.runLater(task);
        return task.get(180, TimeUnit.SECONDS);
    }
}
