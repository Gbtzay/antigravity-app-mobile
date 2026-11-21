package io.github.antigravitymobile.projects;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Android Storage Access Framework (SAF) adapter for {@link ProjectTransfer}.
 *
 * <p>Operates strictly on user-selected document trees via
 * {@link android.content.Intent#ACTION_OPEN_DOCUMENT_TREE} without requesting
 * legacy storage or all-files permissions.</p>
 */
public final class SafProjectBridge {
    private static final String[] PROJECTION = new String[] {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
    };

    private SafProjectBridge() {
    }

    public static ProjectTransfer.ImportSource fromDocumentTree(
            ContentResolver resolver,
            Uri treeUri
    ) throws IOException {
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        String rootName = queryDisplayName(resolver, treeUri, rootDocId);
        if (rootName == null || rootName.trim().isEmpty()) {
            rootName = "imported-project-" + System.currentTimeMillis();
        }
        final String suggestedName = rootName;
        return new ProjectTransfer.ImportSource() {
            @Override
            public String suggestedName() {
                return suggestedName;
            }

            @Override
            public List<ProjectTransfer.ImportEntry> entries() throws IOException {
                List<ProjectTransfer.ImportEntry> result = new ArrayList<>();
                collectTree(resolver, treeUri, rootDocId, "", result);
                return result;
            }
        };
    }

    public static ProjectTransfer.ExportSink toDocumentTree(
            ContentResolver resolver,
            Uri treeUri,
            String projectName
    ) throws IOException {
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId);
        Uri projectDirUri = DocumentsContract.createDocument(
                resolver,
                rootDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                ProjectTransfer.sanitizeProjectName(projectName)
        );
        if (projectDirUri == null) {
            throw new IOException("无法在所选目录中创建导出文件夹: " + projectName);
        }
        Map<String, Uri> directories = new HashMap<>();
        directories.put("", projectDirUri);

        return new ProjectTransfer.ExportSink() {
            @Override
            public void createDirectory(String relativePath) throws IOException {
                ensureDir(relativePath);
            }

            @Override
            public OutputStream openOutput(String relativePath) throws IOException {
                int slash = relativePath.lastIndexOf('/');
                String parentPath = slash < 0 ? "" : relativePath.substring(0, slash);
                String fileName = slash < 0 ? relativePath : relativePath.substring(slash + 1);
                Uri parentUri = ensureDir(parentPath);
                Uri fileUri = DocumentsContract.createDocument(
                        resolver,
                        parentUri,
                        "application/octet-stream",
                        fileName
                );
                if (fileUri == null) {
                    throw new IOException("无法在导出目录创建文件: " + relativePath);
                }
                return resolver.openOutputStream(fileUri, "w");
            }

            private Uri ensureDir(String relativePath) throws IOException {
                Uri existing = directories.get(relativePath);
                if (existing != null) {
                    return existing;
                }
                int slash = relativePath.lastIndexOf('/');
                String parentPath = slash < 0 ? "" : relativePath.substring(0, slash);
                String name = slash < 0 ? relativePath : relativePath.substring(slash + 1);
                Uri parentUri = ensureDir(parentPath);
                Uri created = DocumentsContract.createDocument(
                        resolver,
                        parentUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        name
                );
                if (created == null) {
                    throw new IOException("无法创建导出子目录: " + relativePath);
                }
                directories.put(relativePath, created);
                return created;
            }
        };
    }

    private static void collectTree(
            ContentResolver resolver,
            Uri treeUri,
            String parentDocId,
            String prefix,
            List<ProjectTransfer.ImportEntry> output
    ) throws IOException {
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        try (Cursor cursor = resolver.query(childrenUri, PROJECTION, null, null, null)) {
            if (cursor == null) {
                return;
            }
            while (cursor.moveToNext()) {
                String docId = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                String rel = prefix.isEmpty() ? name : prefix + "/" + name;
                boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                if (isDir) {
                    output.add(new ProjectTransfer.ImportEntry() {
                        @Override
                        public String relativePath() {
                            return rel;
                        }

                        @Override
                        public boolean isDirectory() {
                            return true;
                        }

                        @Override
                        public InputStream openInput() {
                            return null;
                        }
                    });
                    collectTree(resolver, treeUri, docId, rel, output);
                } else {
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                    output.add(new ProjectTransfer.ImportEntry() {
                        @Override
                        public String relativePath() {
                            return rel;
                        }

                        @Override
                        public boolean isDirectory() {
                            return false;
                        }

                        @Override
                        public InputStream openInput() throws IOException {
                            return resolver.openInputStream(docUri);
                        }
                    });
                }
            }
        }
    }

    private static String queryDisplayName(ContentResolver resolver, Uri treeUri, String docId) {
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
        try (Cursor cursor = resolver.query(
                docUri,
                new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME },
                null,
                null,
                null
        )) {
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (RuntimeException ignored) {
            return null;
        }
        return null;
    }
}
