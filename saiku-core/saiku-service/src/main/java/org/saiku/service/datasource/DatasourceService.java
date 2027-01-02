/*
 * Copyright 2012 OSBI Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.saiku.service.datasource;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.saiku.database.dto.MondrianSchema;
import org.saiku.datasources.connection.IConnectionManager;
import org.saiku.datasources.datasource.SaikuDatasource;
import org.saiku.repository.AclEntry;
import org.saiku.repository.IRepositoryObject;
import org.saiku.service.util.RepositoryPaths;
import org.saiku.service.util.exception.SaikuDataSourceException;
import org.saiku.service.util.exception.SaikuDataSourceNotFoundException;
import org.saiku.service.util.exception.SaikuServiceException;

public class DatasourceService implements Serializable {

    private static final long serialVersionUID = -4407446633148181669L;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DatasourceService.class);

    private transient IDatasourceManager datasources;

    private IConnectionManager connectionManager;

    /** saiku#2536 — callbacks fired after every successful repository file
     *  save. Copy-on-write so a listener can be added while saves are in
     *  flight. Listener failures are logged, never propagated to the saver. */
    private final transient CopyOnWriteArrayList<RepositoryFileListener> repositoryFileListeners =
            new CopyOnWriteArrayList<>();

    public void setConnectionManager(IConnectionManager ic) {
        connectionManager = ic;
        datasources = ic.getDataSourceManager();
    }

    public IConnectionManager getConnectionManager() {
        return connectionManager;
    }

    public void addDatasource(SaikuDatasource datasource, boolean overwrite, String[] roles) throws Exception {
        SaikuDatasource ds = getDatasources(roles).get(datasource.getName());

        if (ds == null) {
            datasources.addDatasource(datasource);
        } else {
            if (overwrite) {
                SaikuDatasource toStore = keepStoredPassword(datasource, ds);
                datasources.replaceDatasource(ds.getProperties().getProperty("id"), toStore);
            } else {
                throw new Exception("Datasource Name Already Exists!");
            }
        }
    }

    /**
     * saiku#2340: admin responses no longer carry the {@code password=} line of an advanced/csv blob,
     * so an edit saved without re-typing it arrives with no password. For such a datasource, carry the
     * stored password over; an explicit non-empty password still replaces it.
     */
    static SaikuDatasource keepStoredPassword(SaikuDatasource incoming, SaikuDatasource existing) {
        java.util.Properties in = incoming.getProperties();
        java.util.Properties old = existing.getProperties();
        if (in == null || old == null) {
            return incoming;
        }
        boolean blobMode = "true".equals(in.getProperty("advanced")) || "true".equals(in.getProperty("csv"));
        String incomingPw = in.getProperty("password");
        String storedPw = old.getProperty("password");
        if (!blobMode || (incomingPw != null && !incomingPw.isEmpty()) || storedPw == null || storedPw.isEmpty()) {
            return incoming;
        }
        java.util.Properties merged = new java.util.Properties();
        merged.putAll(in);
        merged.setProperty("password", storedPw);
        return new SaikuDatasource(incoming.getName(), incoming.getType(), merged);
    }

    public SaikuDatasource fetchDataSourceById(String id, String[] roles) throws SaikuDataSourceNotFoundException {
        SaikuDatasource saikuDatasource = null;
        Map<String, SaikuDatasource> datasources = this.getDatasources(roles);
        for (SaikuDatasource currentDatasource : datasources.values()) {
            if (currentDatasource.getProperties().getProperty("id").equals(id)) {
                saikuDatasource = currentDatasource;
                break;
            }
        }
        if (saikuDatasource == null) {
            throw new SaikuDataSourceException("Could not find data source with id: " + id);
        }
        return saikuDatasource;
    }

    public void setLocaleOfDataSource(SaikuDatasource dataSource, String newLocale) throws SaikuDataSourceException {
        String location = dataSource.getProperties().getProperty("location");
        String oldLocale = getOldLocale(location);
        String newLocation = location.replace(oldLocale, newLocale);
        dataSource.getProperties().setProperty("location", newLocation);
    }

    private String getOldLocale(String location) throws SaikuDataSourceException {
        String referenceText = "locale=";
        int start = location.toLowerCase().indexOf(referenceText);
        if (start == -1) {
            throw new SaikuDataSourceException(
                    "Could not find old locale because there is currently no locale defined in the data" + " source");
        } else {
            start += referenceText.length();
            int end = location.indexOf(";", start);
            return location.substring(start, end);
        }
    }

    public void setDatasource(SaikuDatasource datasource) throws Exception {
        datasources.setDatasource(datasource);
    }

    /**
     * saiku#2533: surface the removal outcome so the REST layer can answer an unknown id with
     * 404 instead of a fake 200. A datasource that cannot be removed (descriptor file still
     * there) raises {@link SaikuServiceException} from the datasource manager.
     */
    public boolean removeDatasource(String datasourceId) {
        return datasources.removeDatasource(datasourceId);
    }

    public void removeSchema(String schemaId) {
        datasources.removeSchema(schemaId);
    }

    public SaikuDatasource getDatasource(String datasourceName) {
        return datasources.getDatasource(datasourceName);
    }

    /**
     * Resolve a datasource by connection name first, then fall back to its UUID {@code id} property.
     *
     * <p>saiku#1661: the admin API ({@code /rest/saiku/admin/datasources}) and the cube-designer
     * route ({@code /admin/cube-designer/{dataSourceId}}) hand out the UUID {@code id}, but
     * {@link #getDatasource(String)} keys only by connection name — so profiling by id threw
     * {@code "no Saiku datasource named '<uuid>'"}. Accepting either keeps existing name-based
     * callers working while fixing id-based profiling.
     *
     * @return the matching datasource, or {@code null} if neither name nor id matches
     */
    public SaikuDatasource getDatasourceByIdOrName(String idOrName) {
        if (idOrName == null || idOrName.isEmpty()) {
            return null;
        }
        // Route through the public methods (not the datasources field) so subclasses/stubs that
        // override getDatasource / getDatasources are respected.
        SaikuDatasource byName = getDatasource(idOrName);
        if (byName != null) {
            return byName;
        }
        for (SaikuDatasource ds : getDatasources(null).values()) {
            if (ds.getProperties() != null && idOrName.equals(ds.getProperties().getProperty("id"))) {
                return ds;
            }
        }
        return null;
    }

    public Map<String, SaikuDatasource> getDatasources(String[] roles) {
        return datasources.getDatasources(roles);
    }

    public List<MondrianSchema> getAvailableSchema() {
        return datasources.getMondrianSchema();
    }

    public void addSchema(String schema, String path, String name) throws Exception {
        SchemaClassPolicy.check(schema);
        datasources.addSchema(schema, path, name);
    }

    /**
     * Persist an arbitrary internal file (UTF-8 string content) at {@code path}. Used by the
     * schema-generation save path to write the {@code <schemaName>.generated.json} sidecar
     * alongside the XML. {@code type} is a JCR-style node type hint (e.g. {@code nt:saikufiles});
     * the filesystem implementation ignores it.
     *
     * @return underlying repo status string (non-null), mirroring the manager's contract
     */
    public String saveInternalFile(String path, String content, String type) {
        return datasources.saveInternalFile(path, content, type);
    }

    /**
     * Read an internal file's contents. Returns {@code null} if the file does not exist (the
     * repository layer propagates RepositoryException for genuine I/O errors).
     *
     * <p>Used by the schema-generation re-run path to load a previously-persisted sidecar JSON.
     */
    public String getInternalFileData(String path) {
        try {
            return datasources.getInternalFileData(path);
        } catch (org.saiku.repository.RepositoryException e) {
            // Treat repository errors as "not present" for the caller's convenience; true I/O
            // faults are logged at the manager layer.
            return null;
        }
    }

    /**
     * Delete an internal file (no ACL gate — internal files are server-managed).
     * Best-effort: a missing file is a no-op. Used to purge a dashboard's
     * sidecar comment / history JSONL when the dashboard itself is deleted.
     */
    public void removeInternalFile(String path) {
        datasources.removeInternalFile(path);
    }

    public String saveFile(String content, String path, String name, List<String> roles) {
        return saveFile(content, path, name, roles, name);
    }

    /**
     * Save with the rights of {@code name}, and tell the listeners that {@code writer} wrote it. The
     * two differ when a guest with an authoring token saves: the rights are the token owner's, the
     * content is not.
     */
    public String saveFile(String content, String path, String name, List<String> roles, String writer) {
        String resp = datasources.saveFile(path, content, name, roles);
        if ("Save Okay".equals(resp)) {
            notifyFileSaved(path, content, writer);
        }
        return resp;
    }

    /** saiku#2536 — setter for Spring wiring
     *  ({@code <property name="repositoryFileListeners">}). */
    public void setRepositoryFileListeners(List<RepositoryFileListener> listeners) {
        if (listeners != null) {
            repositoryFileListeners.addAll(listeners);
        }
    }

    /** Fire the saiku#2536 save listeners. A listener failure never fails the
     *  save that triggered it. */
    private void notifyFileSaved(String path, String content, String writer) {
        for (RepositoryFileListener l : repositoryFileListeners) {
            try {
                l.onFileSaved(path, content, writer, this);
            } catch (RuntimeException e) {
                log.warn("RepositoryFileListener {} failed after saving {} by {}", l, path, writer, e);
            }
        }
    }

    private void notifyListeners(String path, String writer, Consumer<RepositoryFileListener> event) {
        for (RepositoryFileListener l : repositoryFileListeners) {
            try {
                event.accept(l);
            } catch (RuntimeException e) {
                log.warn("RepositoryFileListener {} failed after changing {} by {}", l, path, writer, e);
            }
        }
    }

    private void notifyFileRemoved(String path, String writer) {
        notifyListeners(path, writer, l -> l.onFileChangedWithoutSave(path, writer, this));
        notifyListeners(path, writer, l -> l.onFileRemoved(path, writer, this));
    }

    /**
     * Take the home of a deleted user out of use, so that a later account with the same name does not
     * inherit it. The files are archived, not deleted.
     *
     * @throws SaikuServiceException if the home exists and could not be archived
     */
    public void archiveHome(String username) {
        List<String> files = RepositoryPaths.files(
                datasources.getFiles(List.of(), "admin", List.of("ROLE_ADMIN"), "homes/" + username));
        if (datasources.archiveHome(username)) {
            files.forEach(path -> notifyFileRemoved(path, "admin"));
        }
    }

    public String removeFile(String path, String name, List<String> roles) {
        return removeFile(path, name, roles, name);
    }

    /** See {@link #saveFile(String, String, String, List, String)}. */
    public String removeFile(String path, String name, List<String> roles, String writer) {
        String resp = datasources.removeFile(path, name, roles);
        if ("Remove Okay".equals(resp)) {
            notifyFileRemoved(path, writer);
        }
        return resp;
    }

    public String moveFile(String source, String target, String name, List<String> roles) {
        String resp = datasources.moveFile(source, target, name, roles);
        if ("Move Okay".equals(resp)) {
            notifyListeners(source, name, l -> l.onFileChangedWithoutSave(source, name, this));
            notifyListeners(target, name, l -> l.onFileChangedWithoutSave(target, name, this));
            notifyListeners(target, name, l -> l.onFileMoved(source, target, name, this));
        }
        return resp;
    }

    public List<IRepositoryObject> getFiles(List<String> type, String username, List<String> roles) {
        return datasources.getFiles(type, username, roles);
    }

    public List<IRepositoryObject> getFiles(List<String> type, String username, List<String> roles, String path) {
        return datasources.getFiles(type, username, roles, path);
    }

    public String getFileData(String path, String username, List<String> roles) {
        return datasources.getFileData(path, username, roles);
    }

    public void importLegacySchema() {}

    public void importLegacyDatasources() {}

    public void importLegacyUsers() {}

    public void setResourceACL(String file, String acl, String username, List<String> roles) {
        datasources.setACL(file, acl, username, roles);
    }

    public AclEntry getResourceACL(String file, String username, List<String> roles) {
        return datasources.getACL(file, username, roles);
    }

    public byte[] exportRepository() {
        return datasources.exportRepository();
    }

    public void restoreRepository(byte[] data) {
        datasources.restoreRepository(data);
    }

    public void restoreLegacyFiles(byte[] data) {
        datasources.restoreLegacyFiles(data);
    }

    public boolean hasHomeDirectory(String name) {
        return datasources.hasHomeDirectory(name);
    }

    public void createUserHome(String user) {
        datasources.createUser(user);
    }

    private void readObject(ObjectInputStream stream) throws IOException, ClassNotFoundException {
        stream.defaultReadObject();
        datasources = connectionManager.getDataSourceManager();
    }
}
