package io.github.antigravitymobile.runtime;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Validated command, environment, and working directory for a guest process.
 *
 * <p>The command is represented as an argument array. No shell is involved,
 * and the environment is an explicit allowlist rather than an inherited copy
 * of the app process environment.</p>
 */
public final class GuestLaunchSpec {
    private final File executable;
    private final List<String> arguments;
    private final Map<String, String> environment;
    private final File workingDirectory;

    public GuestLaunchSpec(
            File executable,
            List<String> arguments,
            Map<String, String> environment,
            File workingDirectory
    ) {
        this.executable = canonicalExecutable(executable);
        this.arguments = immutableArguments(arguments);
        this.environment = immutableEnvironment(environment);
        this.workingDirectory = canonicalWorkingDirectory(workingDirectory);
    }

    public File executable() {
        return executable;
    }

    public List<String> arguments() {
        return arguments;
    }

    public Map<String, String> environment() {
        return environment;
    }

    public File workingDirectory() {
        return workingDirectory;
    }

    /**
     * Returns the complete command in the order supplied by the caller.
     */
    public List<String> command() {
        List<String> command = new ArrayList<>(arguments.size() + 1);
        command.add(executable.getPath());
        command.addAll(arguments);
        return Collections.unmodifiableList(command);
    }

    private static File canonicalExecutable(File value) {
        if (value == null || !value.isAbsolute()) {
            throw new IllegalArgumentException("访客可执行文件必须使用绝对路径");
        }
        File canonical = canonical(value, "访客可执行文件路径无效");
        if (!canonical.isFile()) {
            throw new IllegalArgumentException("访客可执行文件不是普通文件: " + canonical);
        }
        if (!canonical.canExecute()) {
            throw new IllegalArgumentException("访客可执行文件不可执行: " + canonical);
        }
        return canonical;
    }

    private static File canonicalWorkingDirectory(File value) {
        if (value == null) {
            throw new IllegalArgumentException("访客工作目录不能为空");
        }
        File canonical = canonical(value, "访客工作目录路径无效");
        if (!canonical.isDirectory()) {
            throw new IllegalArgumentException("访客工作目录不是目录: " + canonical);
        }
        return canonical;
    }

    private static File canonical(File value, String message) {
        try {
            return value.getCanonicalFile();
        } catch (IOException failure) {
            throw new IllegalArgumentException(message + ": " + value, failure);
        }
    }

    private static List<String> immutableArguments(List<String> values) {
        if (values == null) {
            throw new IllegalArgumentException("访客参数列表不能为空");
        }
        List<String> copy = new ArrayList<>(values.size());
        for (String value : values) {
            requireString(value, "访客参数");
            copy.add(value);
        }
        return Collections.unmodifiableList(copy);
    }

    private static Map<String, String> immutableEnvironment(Map<String, String> values) {
        if (values == null) {
            throw new IllegalArgumentException("访客环境不能为空");
        }
        Map<String, String> copy = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            requireString(key, "访客环境变量名");
            requireString(value, "访客环境变量值");
            if (key.isEmpty() || key.indexOf('=') >= 0) {
                throw new IllegalArgumentException("访客环境变量名无效");
            }
            copy.put(key, value);
        }
        return Collections.unmodifiableMap(copy);
    }

    private static void requireString(String value, String label) {
        if (value == null || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(label + "包含非法字符");
        }
    }
}
