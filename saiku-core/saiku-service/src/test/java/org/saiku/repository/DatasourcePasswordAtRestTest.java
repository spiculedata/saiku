/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.saiku.datasources.connection.encrypt.CryptoUtil;

/** saiku#2781: a datasource file has its password encrypted, and everything else reads it in plain text. */
public class DatasourcePasswordAtRestTest {

    private static final String PASSWORD = "s3cr3t-marker";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private String oldHome;
    private Path file;
    private FilesystemRepositoryManager manager;

    @Before
    public void setUp() throws Exception {
        oldHome = System.getProperty("saiku.home");
        System.setProperty("saiku.home", tmp.getRoot().getPath());
        Path datasources = tmp.getRoot().toPath().resolve("repo/unknown/datasources");
        Files.createDirectories(datasources);
        Files.createDirectories(datasources.resolveSibling("etc"));
        file = datasources.resolve("sales.sds");
        Constructor<FilesystemRepositoryManager> ctor = FilesystemRepositoryManager.class.getDeclaredConstructor(
                String.class, String.class, ScopedRepo.class, boolean.class);
        ctor.setAccessible(true);
        manager = ctor.newInstance(tmp.getRoot().getPath() + "/repo", "ROLE_USER", new ScopedRepo(), false);
    }

    @After
    public void tearDown() {
        if (oldHome == null) System.clearProperty("saiku.home");
        else System.setProperty("saiku.home", oldHome);
    }

    @Test
    public void aSavedPasswordIsEncryptedAndReadBack() throws Exception {
        DataSource ds = new DataSource();
        ds.setName("sales");
        ds.setType("OLAP");
        ds.setPassword(PASSWORD);
        manager.saveDataSource(ds, "/datasources/sales.sds", "admin");

        assertFalse(Files.readString(file), Files.readString(file).contains(PASSWORD));
        assertEquals("the caller's object is unchanged", PASSWORD, ds.getPassword());
        assertEquals(PASSWORD, load().getPassword());
        assertNull(load().getEncryptpassword());
    }

    @Test
    public void anOldFileIsEncryptedWhenItIsLoaded() throws Exception {
        write(PASSWORD, null);
        assertEquals(PASSWORD, load().getPassword());
        String encrypted = Files.readString(file);
        assertFalse(encrypted, encrypted.contains(PASSWORD));
        assertTrue("the name is as it was", encrypted.contains("<name>sales</name>"));
        assertEquals(PASSWORD, load().getPassword());
        assertEquals("only once", encrypted, Files.readString(file));
    }

    /** The flag was written but never read before, so such a file can have either. */
    @Test
    public void anOldFileWithTheFlagCanHaveAPlainPassword() throws Exception {
        write(PASSWORD, "true");
        assertEquals(PASSWORD, load().getPassword());
        assertFalse(Files.readString(file).contains(PASSWORD));
        assertEquals(PASSWORD, load().getPassword());
    }

    @Test
    public void aPasswordForAnotherKeyIsNotLost() throws Exception {
        String foreign = CryptoUtil.encrypt(PASSWORD);
        foreign = foreign.substring(0, foreign.length() - 6) + (foreign.endsWith("AAAAA=") ? "BBBBB=" : "AAAAA=");
        write(foreign, "true");
        String before = Files.readString(file);
        DataSource loaded = load();
        assertEquals("the file stays", before, Files.readString(file));
        manager.saveDataSource(loaded, "/datasources/sales.sds", "admin");
        assertTrue(Files.readString(file).contains("<password>" + foreign + "</password>"));
    }

    @Test
    public void noPasswordStaysNoPassword() throws Exception {
        write("", null);
        String before = Files.readString(file);
        load();
        assertEquals(before, Files.readString(file));
    }

    private DataSource load() throws Exception {
        return manager.getAllDataSources().get(0);
    }

    private void write(String password, String flag) throws Exception {
        Files.writeString(
                file,
                "<dataSource><name>sales</name><type>OLAP</type>"
                        + (flag == null ? "" : "<encryptpassword>" + flag + "</encryptpassword>")
                        + "<password>" + password + "</password></dataSource>");
    }
}
