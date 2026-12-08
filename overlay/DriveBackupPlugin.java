package com.tem.minerador;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Base64;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Saves rolling app/Anki backups into a user-picked Android document folder (including Drive). */
@CapacitorPlugin(name = "DriveBackup")
public class DriveBackupPlugin extends Plugin {
    private static final String DRIVE_AUTHORITY = "com.google.android.apps.docs.storage";
    private static final String PREFS = "mf_drive_backup";
    private static final String TREE = "tree_uri";
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private OutputStream output;
    private Uri currentUri;
    private String currentName;

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Activity.MODE_PRIVATE);
    }

    @PluginMethod
    public void status(PluginCall call) {
        String uri = prefs().getString(TREE, null);
        boolean configured = false;
        if (uri != null && !uri.isEmpty()) {
            try { configured = DRIVE_AUTHORITY.equals(Uri.parse(uri).getAuthority()); }
            catch (Exception ignored) { }
            if (!configured) prefs().edit().remove(TREE).apply();
        }
        JSObject result = new JSObject();
        result.put("configured", configured);
        call.resolve(result);
    }

    @PluginMethod
    public void chooseFolder(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            Uri driveRoot = DocumentsContract.buildTreeDocumentUri(DRIVE_AUTHORITY, "root");
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, driveRoot);
        }
        startActivityForResult(call, intent, "folderPicked");
    }

    @ActivityCallback
    private void folderPicked(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null
                || result.getData().getData() == null) {
            JSObject cancelled = new JSObject();
            cancelled.put("configured", prefs().contains(TREE));
            cancelled.put("cancelled", true);
            call.resolve(cancelled);
            return;
        }
        Intent data = result.getData();
        Uri uri = data.getData();
        if (!DRIVE_AUTHORITY.equals(uri.getAuthority())) {
            call.reject("Essa pasta é do armazenamento do celular, não do Google Drive. No seletor, abra o menu lateral e escolha Google Drive; depois selecione a pasta de destino.");
            return;
        }
        int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            getContext().getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Exception e) {
            call.reject("O Android não permitiu guardar o acesso à pasta: " + message(e));
            return;
        }
        prefs().edit().putString(TREE, uri.toString()).apply();
        JSObject saved = new JSObject();
        saved.put("configured", true);
        call.resolve(saved);
    }

    @PluginMethod
    public void beginFile(PluginCall call) {
        final String name = call.getString("name");
        String mime = call.getString("mime");
        if (name == null || name.trim().isEmpty()) {
            call.reject("Nome do arquivo ausente");
            return;
        }
        if (mime == null || mime.trim().isEmpty()) mime = "application/octet-stream";
        final String mimeType = mime;
        io.execute(() -> {
            try {
                if (output != null) throw new IllegalStateException("Já há outro arquivo sendo salvo");
                String savedTree = prefs().getString(TREE, null);
                if (savedTree == null) throw new IllegalStateException("Escolha primeiro uma pasta do Google Drive");
                Uri tree = Uri.parse(savedTree);
                Uri document = findOrCreate(tree, name, mimeType);
                OutputStream stream = getContext().getContentResolver().openOutputStream(document, "wt");
                if (stream == null) throw new IllegalStateException("Não consegui abrir o arquivo no Drive");
                output = stream;
                currentUri = document;
                currentName = name;
                call.resolve();
            } catch (Exception e) {
                call.reject("Não consegui criar " + name + " no Drive: " + message(e));
            }
        });
    }

    @PluginMethod
    public void writeChunk(PluginCall call) {
        final String encoded = call.getString("data");
        if (encoded == null) {
            call.reject("Dados do bloco ausentes");
            return;
        }
        io.execute(() -> {
            try {
                if (output == null) throw new IllegalStateException("Nenhum backup está aberto");
                output.write(Base64.decode(encoded, Base64.DEFAULT));
                call.resolve();
            } catch (Exception e) {
                call.reject("Falha ao enviar dados ao Drive: " + message(e));
            }
        });
    }

    @PluginMethod
    public void finishFile(PluginCall call) {
        io.execute(() -> {
            try {
                if (output == null) throw new IllegalStateException("Nenhum backup está aberto");
                output.flush();
                output.close();
                output = null;
                String finishedName = currentName;
                currentUri = null;
                currentName = null;
                if (finishedName != null) {
                    if (finishedName.startsWith("Minerador-Anki-")) prune("Minerador-Anki-", "Minerador-Anki-manual.colpkg");
                    else if (finishedName.startsWith("Minerador-copia")) {
                        prune("Minerador-copia", "Minerador-copia.json");
                        prune("Minerador-Anki-", "Minerador-Anki-manual.colpkg");
                    }
                }
                call.resolve();
            } catch (Exception e) {
                closeOutput();
                call.reject("Não consegui concluir o backup: " + message(e));
            }
        });
    }

    @PluginMethod
    public void abortFile(PluginCall call) {
        io.execute(() -> {
            closeOutput();
            Uri uri = currentUri;
            currentUri = null;
            currentName = null;
            if (uri != null) {
                try { DocumentsContract.deleteDocument(getContext().getContentResolver(), uri); }
                catch (Exception ignored) { }
            }
            call.resolve();
        });
    }

    private Uri findOrCreate(Uri tree, String name, String mime) throws Exception {
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
        String[] columns = { DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME };
        try (Cursor cursor = getContext().getContentResolver().query(children, columns, null, null, null)) {
            if (cursor != null) {
                int idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                int nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                while (cursor.moveToNext()) {
                    if (nameCol >= 0 && name.equals(cursor.getString(nameCol))) {
                        String id = cursor.getString(idCol);
                        return DocumentsContract.buildDocumentUriUsingTree(tree, id);
                    }
                }
            }
        }
        Uri created = DocumentsContract.createDocument(getContext().getContentResolver(), parent, mime, name);
        if (created == null) throw new IllegalStateException("O Drive não criou o arquivo");
        return created;
    }

    private void prune(String prefix, String keepName) {
        try {
            String savedTree = prefs().getString(TREE, null);
            if (savedTree == null) return;
            Uri tree = Uri.parse(savedTree);
            String rootId = DocumentsContract.getTreeDocumentId(tree);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
            String[] columns = { DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME };
            List<NamedDocument> docs = new ArrayList<>();
            try (Cursor cursor = getContext().getContentResolver().query(children, columns, null, null, null)) {
                if (cursor == null) return;
                int idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                int nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                while (cursor.moveToNext()) {
                    String name = nameCol >= 0 ? cursor.getString(nameCol) : "";
                    if (name.startsWith(prefix) && !name.equals(keepName)) {
                        docs.add(new NamedDocument(name, DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(idCol))));
                    }
                }
            }
            Collections.sort(docs, Comparator.comparing((NamedDocument d) -> d.name).reversed());
            for (int i = 14; i < docs.size(); i++) {
                try { DocumentsContract.deleteDocument(getContext().getContentResolver(), docs.get(i).uri); }
                catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
            // Cleanup is best effort; a provider may not support listing or deletion.
        }
    }

    private static final class NamedDocument {
        final String name;
        final Uri uri;
        NamedDocument(String name, Uri uri) { this.name = name; this.uri = uri; }
    }

    private void closeOutput() {
        try { if (output != null) output.close(); } catch (Exception ignored) { }
        output = null;
    }

    private static String message(Exception e) {
        String s = e.getMessage();
        return s == null || s.isEmpty() ? e.getClass().getSimpleName() : s;
    }
}
