/*
 *   Copyright 2012 OSBI Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */
package org.saiku.datasources.connection;

import java.sql.Connection;
import java.util.Properties;

/**
 * @author pmac
 */
public interface ISaikuConnection {

    String OLAP_DATASOURCE = "OLAP"; // $NON-NLS-1$
    String OSSIE_DATASOURCE = "OSSIE"; // $NON-NLS-1$

    /** Property key for the path to the Ossie YAML file backing an OSSIE datasource. */
    String OSSIE_YAML_KEY = "ossieYaml"; // $NON-NLS-1$
    /** Property key for the Ossie {@code semantic_model[].name} to expose when the document has
     *  multiple; optional (defaults to the first entry). */
    String OSSIE_MODEL_KEY = "ossieModel"; // $NON-NLS-1$

    /** Optional HTTP(S) cell-link template on the {@code .sds} ({@code <cellLinkUrl>}). */
    String CELL_LINK_URL_KEY = "cellLinkUrl"; // $NON-NLS-1$

    String NAME_KEY = "name"; // $NON-NLS-1$
    String DRIVER_KEY = "driver"; // $NON-NLS-1$
    String URL_KEY = "location"; // $NON-NLS-1$
    String USERNAME_KEY = "username"; // $NON-NLS-1$
    String PASSWORD_KEY = "password"; // $NON-NLS-1$
    String SECURITY_ENABLED_KEY = "security.enabled"; // $NON-NLS-1$
    String SECURITY_TYPE_KEY = "security.type"; // $NON-NLS-1$
    String SECURITY_TYPE_SPRING2MONDRIAN_VALUE = "one2one"; // $NON-NLS-1$
    String SECURITY_TYPE_SPRINGLOOKUPMONDRIAN_VALUE = "lookup"; // $NON-NLS-1$
    String SECURITY_TYPE_PASSTHROUGH_VALUE = "passthrough"; // $NON-NLS-1$
    String SECURITY_LOOKUP_KEY = "security.mapping"; // $NON-NLS-1$
    /** saiku#2583 — explicit raw-SQL grant for the SQL workbench on a {@code lookup} datasource:
     *  {@code true} lets mapped non-admin callers run workbench SQL against the underlying tables.
     *  Mondrian cube and member restrictions never apply to that SQL, so the grant is a deliberate
     *  administrator decision, not something a {@code security.mapping} entry implies. */
    String SECURITY_SQL_GRANT_KEY = "security.sqlGrant"; // $NON-NLS-1$

    String DATASOURCE_PROCESSORS = "datasource.processors"; // $NON-NLS-1$
    String CONNECTION_PROCESSORS = "connection.processors"; // $NON-NLS-1$
    String PASSWORD_ENCRYPT_KEY = "encrypt.password"; // $NON-NLS-1$

    String[] KEYS = new String[] {
        NAME_KEY,
        DRIVER_KEY,
        URL_KEY,
        USERNAME_KEY,
        PASSWORD_KEY,
        SECURITY_ENABLED_KEY,
        SECURITY_TYPE_KEY,
        SECURITY_TYPE_PASSTHROUGH_VALUE,
        SECURITY_TYPE_SPRING2MONDRIAN_VALUE,
        SECURITY_TYPE_SPRINGLOOKUPMONDRIAN_VALUE,
        SECURITY_SQL_GRANT_KEY,
        DATASOURCE_PROCESSORS,
        CONNECTION_PROCESSORS,
        PASSWORD_ENCRYPT_KEY
    };

    String[] DATASOURCES = new String[] {OLAP_DATASOURCE, OSSIE_DATASOURCE};

    /**
     * Sets the properties to be used when the connection is made. The standard keys for the properties are defined in
     * this interface
     *
     * @param props
     */
    void setProperties(Properties props);

    /**
     * @param props Datasource connection properties
     * @return true if the connection was successful
     */
    boolean connect(Properties props) throws Exception;

    boolean connect() throws Exception;

    boolean clearCache() throws Exception;

    /**
     * @return true if the connection has been properly initialized.
     */
    boolean initialized();

    /**
     * returns the type of connection
     *
     * @return
     */
    String getDatasourceType();

    Connection getConnection();

    String getName();

    Properties getProperties();
}
