package io.github.antigravitymobile.projects;

import io.github.antigravitymobile.install.AppLayout;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class ProjectTransferTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void importsAndExportsProjectWithoutHomeOrCredentials() throws Exception {
        AppLayout layout = new AppLayout(temp.newFolder("antigravity"));
        layout.ensureDirectories();
        // Put sensitive file in home/ to ensure export never touches it.
        Files.write(
                new File(layout.homeDirectory(), "secret-token.txt").toPath(),
                "do-not-export".getBytes(StandardCharsets.UTF_8)
        );
        ProjectTransfer transfer = new ProjectTransfer(layout);

        ProjectTransfer.TransferSummary imported = transfer.importProject(
                new ProjectTransfer.ImportSource() {
                    @Override
                    public String suggestedName() {
                        return "agent-smoke";
                    }

                    @Override
                    public List<ProjectTransfer.ImportEntry> entries() {
                        return Arrays.asList(
                                dirEntry("src"),
                                fileEntry("README.md", "hello smoke"),
                                fileEntry("src/main.sh", "echo ok\n")
                        );
                    }
                }
        );

        assertEquals("agent-smoke", imported.projectName());
        assertEquals(2, imported.filesCopied());
        assertEquals(Collections.singletonList("agent-smoke"), transfer.listProjects());

        Map<String, byte[]> exported = new LinkedHashMap<>();
        ProjectTransfer.TransferSummary exportedSummary = transfer.exportProject(
                "agent-smoke",
                new ProjectTransfer.ExportSink() {
                    @Override
                    public void createDirectory(String relativePath) {
                    }

                    @Override
                    public OutputStream openOutput(String relativePath) {
                        return new ByteArrayOutputStream() {
                            @Override
                            public void close() throws IOException {
                                super.close();
                                exported.put(relativePath, toByteArray());
                            }
                        };
                    }
                }
        );

        assertEquals(2, exportedSummary.filesCopied());
        assertEquals("hello smoke", new String(exported.get("README.md"), StandardCharsets.UTF_8));
        assertEquals("echo ok\n", new String(exported.get("src/main.sh"), StandardCharsets.UTF_8));
        assertFalse(exported.containsKey("secret-token.txt"));
    }

    @Test
    public void rejectsPathTraversalOnImportAndExport() throws Exception {
        AppLayout layout = new AppLayout(temp.newFolder("antigravity"));
        ProjectTransfer transfer = new ProjectTransfer(layout);

        try {
            transfer.importProject(new ProjectTransfer.ImportSource() {
                @Override
                public String suggestedName() {
                    return "safe-name";
                }

                @Override
                public List<ProjectTransfer.ImportEntry> entries() {
                    return Collections.singletonList(fileEntry("../escape.txt", "bad"));
                }
            });
            fail("traversal entry must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("非法"));
        }

        try {
            transfer.exportProject("../home", new ProjectTransfer.ExportSink() {
                @Override
                public void createDirectory(String relativePath) {
                }

                @Override
                public OutputStream openOutput(String relativePath) {
                    return new ByteArrayOutputStream();
                }
            });
            fail("exporting ../home must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("非法"));
        }
    }

    @Test
    public void rejectsSymlinksDuringExport() throws Exception {
        AppLayout layout = new AppLayout(temp.newFolder("antigravity"));
        layout.ensureDirectories();
        File projectDir = new File(layout.projectsDirectory(), "linked-project");
        assertTrue(projectDir.mkdirs());
        File secret = new File(layout.homeDirectory(), "secret.txt");
        Files.write(secret.toPath(), "secret".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(
                new File(projectDir, "leak.txt").toPath(),
                secret.toPath()
        );

        ProjectTransfer transfer = new ProjectTransfer(layout);
        try {
            transfer.exportProject("linked-project", new ProjectTransfer.ExportSink() {
                @Override
                public void createDirectory(String relativePath) {
                }

                @Override
                public OutputStream openOutput(String relativePath) {
                    return new ByteArrayOutputStream();
                }
            });
            fail("symlink export must be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("符号链接"));
        }
    }

    private static ProjectTransfer.ImportEntry dirEntry(String path) {
        return new ProjectTransfer.ImportEntry() {
            @Override
            public String relativePath() {
                return path;
            }

            @Override
            public boolean isDirectory() {
                return true;
            }

            @Override
            public InputStream openInput() {
                return null;
            }
        };
    }

    private static ProjectTransfer.ImportEntry fileEntry(String path, String content) {
        return new ProjectTransfer.ImportEntry() {
            @Override
            public String relativePath() {
                return path;
            }

            @Override
            public boolean isDirectory() {
                return false;
            }

            @Override
            public InputStream openInput() {
                return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
            }
        };
    }
}
