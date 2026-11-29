package io.github.ralfspoeth.xldr.xlet.test;

import io.github.ralfspoeth.xldr.xlet.XldrServlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The servlet, without a container.
 * <p>
 * A container would be the wrong instrument for nearly all of this. What matters
 * here is the decisions - which requests are refused, and with which status - and
 * every one of them is made from five methods of the request, none of which needs a
 * socket, a deployment or a web server to answer. Only the two tests that really
 * load need a database, and they get an in-memory one.
 * <p>
 * Every refusal also asserts that no connection was taken. That is not ceremony:
 * each of them is settled before a connection is wanted, and one that quietly took
 * a connection anyway would be a leak nobody noticed until the pool ran dry. The
 * status code alone would not catch it.
 */
class XldrServletTest {

    private static final String JDBC_URL = "jdbc:h2:mem:xlettest;DB_CLOSE_DELAY=-1";

    private static final String PEOPLE_SPEC = """
            {
              "input": {
                "mimeType": "text/csv",
                "properties": { "fieldSeparator": "," },
                "recordSelectors": [
                  { "name": "people", "fieldSelectors": [
                      {"name": "id",   "selector": "id",   "type": "TEXT"},
                      {"name": "name", "selector": "name", "type": "TEXT"}
                  ] }
                ]
              },
              "mapping": [
                { "recordSelector": "people", "table": "person", "fieldMapping": [
                    {"fieldSelector": "id",   "column": "id"},
                    {"fieldSelector": "name", "column": "name"}
                ] }
              ]
            }
            """;

    /**
     * The same name in the other format, and valid as XML - a file holding JSON
     * under a {@code .xml} name would fail at the parse, and the collision test
     * would then pass for the wrong reason.
     */
    private static final String PEOPLE_SPEC_XML = """
            <?xml version='1.0'?>
            <mappingSpec>
                <input mimeType="text/csv"/>
            </mappingSpec>
            """;

    private static final byte[] TWO_PEOPLE = """
            id,name
            1,Alice
            2,Bob
            """.getBytes(UTF_8);

    /**
     * Exposes {@code doPost}, which is protected, and supplies the
     * {@code DataSource} through the seam {@link XldrServlet#dataSource()} exists
     * for. Calling {@code doPost} directly rather than {@code service} keeps these
     * tests about this servlet instead of about {@code HttpServlet}'s dispatch.
     */
    private static class Testable extends XldrServlet {
        private final DataSource dataSource;

        Testable(DataSource dataSource) {
            this.dataSource = dataSource;
        }

        @Override
        protected @NonNull DataSource dataSource() {
            return dataSource;
        }

        void post(HttpServletRequest request, Proxies.Recorded response) throws IOException {
            doPost(request, response.response());
        }
    }

    @BeforeEach
    void freshDatabase() throws SQLException {
        try (var conn = DriverManager.getConnection(JDBC_URL);
             var stmt = conn.createStatement()) {
            stmt.execute("drop table if exists person");
            stmt.execute("create table person(id varchar(10), name varchar(50))");
        }
    }

    private static ServletConfig configWith(Map<String, String> specs, Map<String, String> initParams) {
        return Proxies.config(Proxies.context(specs, Map.of()), initParams);
    }

    private static Testable started(Map<String, String> initParams, Proxies.Counting dataSource) throws ServletException {
        var servlet = new Testable(dataSource.dataSource());
        servlet.init(configWith(Map.of(Proxies.SPECS + "people.json", PEOPLE_SPEC), initParams));
        return servlet;
    }

    // ---- specs from a directory, for a deployment with no /WEB-INF/ ------------

    /**
     * The {@code specs} parameter, which exists because
     * {@code getResourcePaths("/WEB-INF/specs/")} needs a war and an application
     * packaged as an executable jar has no {@code /WEB-INF/} to answer with. This
     * branch is the one no other test touches: every case above goes through the
     * container, which is exactly the deployment shape the parameter is for
     * deployments that cannot use.
     */
    @Test
    void readsSpecsFromAdirectoryWhenOneIsNamed(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("people.json"), PEOPLE_SPEC);
        var counting = Proxies.dataSource(JDBC_URL);
        var servlet = new Testable(counting.dataSource());

        // no resource paths at all, as a fat jar's container would offer none
        servlet.init(configWith(Map.of(), Map.of("specs", dir.toString())));

        // and it is not merely registered: a POST names it and loads through it
        var response = new Proxies.Recorded();
        servlet.post(Proxies.post("text/csv", Map.of("spec", "people"),
                "id,name\n1,Alice\n".getBytes(UTF_8)), response);
        assertEquals(200, response.status(), response.body());
    }

    /**
     * A spec added to the directory is served after a reload, and not before.
     * <p>
     * The "not before" half is the one worth asserting: the servlet reads its
     * specs in {@code init()} and would otherwise never look again, so without
     * it this test would pass against an implementation that read the directory
     * on every request - a different and much worse design, since a spec that
     * stopped parsing would then be a 500 rather than a refusal to reload.
     */
    @Test
    void servesAspecAddedToTheDirectoryOnlyAfterAreload(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("people.json"), PEOPLE_SPEC);
        var servlet = new Testable(Proxies.dataSource(JDBC_URL).dataSource());
        servlet.init(configWith(Map.of(), Map.of("specs", dir.toString())));

        Files.writeString(dir.resolve("others.json"), PEOPLE_SPEC);
        var before = new Proxies.Recorded();
        servlet.post(Proxies.post("text/csv", Map.of("spec", "others"), TWO_PEOPLE), before);
        assertEquals(404, before.status(), "the file is there; the servlet has not looked again");

        servlet.reloadSpecs();

        var after = new Proxies.Recorded();
        servlet.post(Proxies.post("text/csv", Map.of("spec", "others"), TWO_PEOPLE), after);
        assertEquals(200, after.status(), after.body());
    }

    /**
     * A reload that cannot read the directory leaves the servlet serving what it
     * already had.
     * <p>
     * This is the property that makes reloading safe to offer: a bad edit, or a
     * spec naming a mimeType no adapter reads, must not be able to take down a
     * deployment that was working a second ago. The new registry is built
     * completely before anything is swapped, and that ordering is what this
     * holds down.
     */
    @Test
    void afailedReloadKeepsTheSpecsItAlreadyHad(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("people.json"), PEOPLE_SPEC);
        var servlet = new Testable(Proxies.dataSource(JDBC_URL).dataSource());
        servlet.init(configWith(Map.of(), Map.of("specs", dir.toString())));

        Files.writeString(dir.resolve("broken.json"), "{ this is not a spec");
        assertThrows(ServletException.class, servlet::reloadSpecs,
                "a spec that will not parse should fail the reload");

        var response = new Proxies.Recorded();
        servlet.post(Proxies.post("text/csv", Map.of("spec", "people"), TWO_PEOPLE), response);
        assertEquals(200, response.status(),
                "the spec that was working before the failed reload still works");
    }

    /** a directory that is not there is a deployment failure, not an empty registry */
    @Test
    void refusesAspecsDirectoryThatIsNotThere(@TempDir Path dir) {
        var missing = dir.resolve("nowhere");
        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class, () -> servlet.init(
                configWith(Map.of(), Map.of("specs", missing.toString()))));
        assertAll(
                () -> assertTrue(thrown.getMessage().contains("specs"), thrown.getMessage()),
                () -> assertTrue(thrown.getMessage().contains(missing.toString()), thrown.getMessage()));
    }

    /** an empty one likewise: nothing to load with is nothing to start with */
    @Test
    void refusesAnEmptySpecsDirectory(@TempDir Path dir) {
        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class, () -> servlet.init(
                configWith(Map.of(), Map.of("specs", dir.toString()))));
        assertTrue(thrown.getMessage().contains(dir.toString()), thrown.getMessage());
    }

    /**
     * And the same collision rule as the war path: the base name is the name, so
     * people.json and people.xml claim one name twice. A rule that held in one
     * source and not the other would be the worse kind of difference.
     */
    @Test
    void refusesTwoSpecsOfTheSameNameInAdirectory(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("people.json"), PEOPLE_SPEC);
        Files.writeString(dir.resolve("people.xml"), PEOPLE_SPEC_XML);
        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class, () -> servlet.init(
                configWith(Map.of(), Map.of("specs", dir.toString()))));
        assertTrue(thrown.getMessage().contains("people"), thrown.getMessage());
    }

    /**
     * A dotfile in the specs directory is metadata, not a spec it should
     * choke on.
     *
     * <p>Every other file there is read as a spec and refused if no reader
     * recognises it, which is right for a misspelled extension and was wrong
     * for the files that arrive without being put there. {@code .DS_Store}
     * appears the first time somebody opens the folder in a Finder window;
     * {@code .gitignore} appears the moment the directory becomes a git
     * working tree, which is a sensible thing to do with configuration that
     * decides what SQL runs. Either one stopped the servlet from starting,
     * and blamed the file for not being a spec.
     *
     * <p>Asserted alongside a spec that does load, because "skips dotfiles"
     * and "reads nothing at all" would otherwise look the same.
     */
    @Test
    void ignoresDotfilesInAspecsDirectory(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("people.json"), PEOPLE_SPEC);
        Files.writeString(dir.resolve(".DS_Store"), "\0\0 not a spec and never was");
        Files.writeString(dir.resolve(".gitignore"), "*.tmp\n");

        var servlet = new Testable(Proxies.dataSource(JDBC_URL).dataSource());
        servlet.init(configWith(Map.of(), Map.of("specs", dir.toString())));

        var recorded = new Proxies.Recorded();
        servlet.post(Proxies.post("text/csv", Map.of("spec", "people"), TWO_PEOPLE), recorded);
        assertEquals(200, recorded.status(), recorded.body());
    }

    /**
     * And a file with no extension that is <em>not</em> a dotfile is still
     * refused, which is the boundary the rule above has to keep. Skipping
     * everything a reader does not recognise would let a misspelled
     * {@code customers.jsn} become a 404 long after the deployment that
     * should have reported it.
     */
    @Test
    void stillRefusesAfileThatIsNotASpec(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("people.json"), PEOPLE_SPEC);
        Files.writeString(dir.resolve("README"), "the specs live here");

        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class, () -> servlet.init(
                configWith(Map.of(), Map.of("specs", dir.toString()))));
        assertTrue(thrown.getMessage().contains("README"), thrown.getMessage());
    }

    @Test
    void refusesToStartWithoutSpecs() {
        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class,
                () -> servlet.init(configWith(Map.of(), Map.of())));
        assertTrue(thrown.getMessage().contains(Proxies.SPECS), thrown.getMessage());
    }

    @Test
    void refusesASpecThatWillNotParse() {
        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class, () -> servlet.init(configWith(
                Map.of(Proxies.SPECS + "broken.json", "{ \"input\": "), Map.of())));
        assertTrue(thrown.getMessage().contains("broken.json"), thrown.getMessage());
    }

    /**
     * A spec whose format no module on the path reads would load nothing, and would
     * say so once per request forever. Better to refuse to deploy.
     */
    @Test
    void refusesASpecNoAdapterReads() {
        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class, () -> servlet.init(configWith(
                Map.of(Proxies.SPECS + "exotic.json", PEOPLE_SPEC.replace("text/csv", "application/x-nonesuch")),
                Map.of())));
        assertAll(
                () -> assertTrue(thrown.getMessage().contains("application/x-nonesuch"), thrown.getMessage()),
                () -> assertTrue(thrown.getMessage().contains("module path"), thrown.getMessage()));
    }

    /**
     * The base name is the spec's name, so {@code people.json} and
     * {@code people.xml} are one name claimed twice. Settling it by precedence
     * would mean loading through whichever the container happened to list first.
     */
    @Test
    void refusesTwoSpecsOfTheSameName() {
        var servlet = new Testable(Proxies.dataSource(null).dataSource());
        var thrown = assertThrows(ServletException.class, () -> servlet.init(configWith(
                Map.of(Proxies.SPECS + "people.json", PEOPLE_SPEC,
                        Proxies.SPECS + "people.xml", PEOPLE_SPEC_XML),
                Map.of())));
        assertAll(
                () -> assertTrue(thrown.getMessage().contains("people"), thrown.getMessage()),
                // for the collision, and not for a parse failure that came first
                () -> assertTrue(thrown.getMessage().contains("two specs"), thrown.getMessage()));
    }

    // ---- what it refuses to load --------------------------------------------

    @Test
    void refusesAPathBelowItsMapping() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of(), dataSource).post(
                Proxies.post("text/csv", Map.of("spec", "people"), TWO_PEOPLE, "/people", 20), response);
        assertEquals(400, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
        assertTrue(response.body().contains("/people"), response.body());
    }

    /**
     * The refusal that keeps {@code getParameter} honest: for a form-encoded
     * request the container reads the body to answer it, and the load would then
     * see an empty stream and report success over nothing at all.
     */
    @Test
    void refusesAFormEncodedRequest() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of(), dataSource).post(
                Proxies.post("application/x-www-form-urlencoded", Map.of("spec", "people"), TWO_PEOPLE), response);
        assertEquals(415, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
    }

    @Test
    void refusesARequestNamingNoSpec() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of(), dataSource).post(Proxies.post("text/csv", Map.of(), TWO_PEOPLE), response);
        assertEquals(400, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
        // the message lists what there is, so the caller can fix it
        assertTrue(response.body().contains("people"), response.body());
    }

    @Test
    void refusesASpecItDoesNotHave() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of(), dataSource).post(
                Proxies.post("text/csv", Map.of("spec", "salaries"), TWO_PEOPLE), response);
        assertEquals(404, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
        assertAll(
                () -> assertTrue(response.body().contains("salaries"), response.body()),
                () -> assertTrue(response.body().contains("people"), response.body()));
    }

    /**
     * The spec chooses the adapter; the request only has to offer something that
     * adapter reads. A CSV spec sent JSON is a mistake worth naming, rather than a
     * parse failure half way through the body.
     */
    @Test
    void refusesAContentTypeTheAdapterDoesNotRead() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of(), dataSource).post(
                Proxies.post("application/json", Map.of("spec", "people"), TWO_PEOPLE), response);
        assertEquals(415, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
        assertAll(
                () -> assertTrue(response.body().contains("text/csv"), response.body()),
                () -> assertTrue(response.body().contains("application/json"), response.body()));
    }

    /**
     * Offering nothing is a different mistake from offering the wrong thing, and
     * gets a sentence of its own. The status is the same 415 either way - what is
     * being tested is that the caller is told which of the two they did.
     */
    @Test
    void refusesARequestWithNoContentTypeAtAll() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of(), dataSource).post(
                Proxies.post(null, Map.of("spec", "people"), TWO_PEOPLE), response);
        assertEquals(415, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
        assertAll(
                () -> assertTrue(response.body().contains("no Content-Type"), response.body()),
                // and still says what the spec would have read, so the fix is obvious
                () -> assertTrue(response.body().contains("text/csv"), response.body()));
    }

    @Test
    void refusesABodyThatDeclaresItselfTooLarge() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of("maxBytes", "10"), dataSource).post(
                Proxies.post("text/csv", Map.of("spec", "people"), TWO_PEOPLE, null, 5_000), response);
        assertEquals(413, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
    }

    /**
     * And one that declares nothing, or lies. The limit is enforced as the body is
     * written, so a client streaming forever fills no disk - and the refusal still
     * arrives before a connection is taken.
     */
    @Test
    void refusesABodyThatTurnsOutTooLarge() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of("maxBytes", "10"), dataSource).post(
                Proxies.post("text/csv", Map.of("spec", "people"), TWO_PEOPLE, null, -1L), response);
        assertEquals(413, response.status(), response.body());
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
        assertEquals(List.of(), rows(), "and nothing was loaded");
    }

    /**
     * With no permits at all every request is refused at once, which makes the
     * overload path deterministic. A caller is told to come back rather than left
     * to time out - a timeout becomes a retry, and a retry a second copy of the
     * same data.
     */
    @Test
    void refusesToQueueWhenThereIsNoRoom() throws Exception {
        var dataSource = Proxies.dataSource(null);
        var response = new Proxies.Recorded();
        started(Map.of("maxConcurrentLoads", "0", "acquireTimeoutMillis", "0"), dataSource)
                .post(Proxies.post("text/csv", Map.of("spec", "people"), TWO_PEOPLE), response);
        assertEquals(503, response.status(), response.body());
        assertEquals("1", response.header("Retry-After"));
        assertEquals(0, dataSource.connectionsTaken(), "no connection should have been taken");
    }

    // ---- and what it loads ---------------------------------------------------

    @Test
    void loadsTheBodyThroughTheNamedSpec() throws Exception {
        var response = new Proxies.Recorded();
        started(Map.of(), Proxies.dataSource(JDBC_URL))
                .post(Proxies.post("text/csv", Map.of("spec", "people"), TWO_PEOPLE), response);
        assertEquals(200, response.status(), response.body());
        assertAll(
                () -> assertTrue(response.body().contains("2"), response.body()),
                () -> assertEquals(List.of("1:Alice", "2:Bob"), rows()));
    }

    /**
     * The charset is the request's business and not the spec's, so a content type
     * carrying one is still the type the adapter was asked about.
     */
    @Test
    void ignoresTheCharsetOnTheContentType() throws Exception {
        var response = new Proxies.Recorded();
        started(Map.of(), Proxies.dataSource(JDBC_URL))
                .post(Proxies.post("text/csv; charset=UTF-8", Map.of("spec", "people"), TWO_PEOPLE), response);
        assertEquals(200, response.status(), response.body());
        assertEquals(2, rows().size(), response.body());
    }

    /**
     * The {@code schema} init-param decides which schema the rows land in - the
     * servlet's counterpart of a feed's {@code target.properties}, and the reason
     * a spec need not name one: the same spec is meant to travel from test to
     * production unchanged.
     * <p>
     * Two schemas hold a table of the same name, and the assertion is not only
     * that the rows arrived but that the other is still empty. Without that half
     * this would pass against no qualification at all, the unqualified insert
     * finding whichever table the session's search path reached first - which is
     * precisely the accident the setting exists to remove.
     */
    @Test
    void loadsIntoTheSchemaTheInitParamNames() throws Exception {
        try (var conn = DriverManager.getConnection(JDBC_URL);
             var stmt = conn.createStatement()) {
            for (var schema : List.of("staging", "elsewhere")) {
                stmt.execute("drop schema if exists " + schema + " cascade");
                stmt.execute("create schema " + schema);
                stmt.execute("create table " + schema + ".person(id varchar(10), name varchar(50))");
            }
        }
        var response = new Proxies.Recorded();
        started(Map.of("schema", "staging"), Proxies.dataSource(JDBC_URL))
                .post(Proxies.post("text/csv; charset=UTF-8", Map.of("spec", "people"), TWO_PEOPLE), response);

        assertAll(
                () -> assertEquals(200, response.status(), response.body()),
                () -> assertEquals(2, rowsIn("staging").size(), "the schema the init-param named"),
                () -> assertEquals(List.of(), rowsIn("elsewhere"), "and nowhere else"),
                () -> assertEquals(List.of(), rows(), "nor the unqualified table"));
    }

    /**
     * A blank init-param is no setting rather than a schema named the empty
     * string, which would have produced a leading dot in every statement.
     */
    @Test
    void ablankSchemaIsNoSchema() throws Exception {
        var response = new Proxies.Recorded();
        started(Map.of("schema", "   "), Proxies.dataSource(JDBC_URL))
                .post(Proxies.post("text/csv; charset=UTF-8", Map.of("spec", "people"), TWO_PEOPLE), response);
        assertAll(
                () -> assertEquals(200, response.status(), response.body()),
                () -> assertEquals(2, rows().size(), "loaded unqualified, as with no setting at all"));
    }

    /**
     * A catalog this database will not take stops the servlet coming up, rather
     * than surfacing as a 500 on the first load.
     * <p>
     * PostgreSQL is the case - it cannot qualify across databases - and there is
     * none here, so the connection reports what one would. That is not a fake
     * database: what is under test is when we react to what a driver says, and
     * the saying is the input.
     */
    @Test
    void acatalogTheDatabaseCannotTakeStopsInitialisation() {
        var thrown = assertThrows(ServletException.class,
                () -> started(Map.of("catalog", "warehouse"), denyingCatalogs()));
        assertAll(
                () -> assertTrue(thrown.getMessage().contains("warehouse"), thrown.getMessage()),
                () -> assertTrue(thrown.getMessage().contains("PostgreSQL"), thrown.getMessage()));
    }

    /**
     * And a deployment naming no target asks the database nothing at startup.
     * <p>
     * Worth pinning rather than assuming. The servlet has never taken a
     * connection in {@code init()}, so checking unconditionally would mean a
     * database that is down at deploy time keeps the whole application from
     * coming up - a change this setting has no business making for deployments
     * that never asked for it.
     */
    @Test
    void withoutAtargetInitialisationTakesNoConnection() throws Exception {
        var dataSource = Proxies.dataSource(JDBC_URL);
        started(Map.of(), dataSource);
        assertEquals(0, dataSource.connectionsTaken(), "init() should not have needed the database");
    }

    /** the real H2, reporting as a database that takes no catalog in an insert */
    private static Proxies.Counting denyingCatalogs() {
        var real = Proxies.dataSource(JDBC_URL);
        return real.reporting(Map.of(
                "supportsCatalogsInDataManipulation", false,
                "getDatabaseProductName", "PostgreSQL",
                "getCatalogTerm", "database"));
    }

    private static List<String> rowsIn(String schema) throws SQLException {
        var found = new ArrayList<String>();
        try (var conn = DriverManager.getConnection(JDBC_URL);
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("select id, name from " + schema + ".person order by id")) {
            while (rs.next()) {
                found.add(rs.getString(1) + ":" + rs.getString(2));
            }
        }
        return found;
    }

    private static List<String> rows() throws SQLException {
        var found = new ArrayList<String>();
        try (var conn = DriverManager.getConnection(JDBC_URL);
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("select id, name from person order by id")) {
            while (rs.next()) {
                found.add(rs.getString(1) + ":" + rs.getString(2));
            }
        }
        return found;
    }

    // ── What the woven @Log methods actually emit ────────────────────────────

    /**
     * The five {@code @Log} methods, observed rather than assumed.
     *
     * <p>The build proves they were woven - the plugin reports it and the
     * synthetic helpers are in the class files. It does not prove the records
     * read well, and that is the only thing anybody will care about at three
     * in the morning. So this drives them the way a deployment does, through
     * {@code init} and one post, and reads what came out.
     *
     * <p>Through {@code java.util.logging}, because that is where
     * {@code System.Logger} lands by default and therefore what a deployment
     * sees. {@code DEBUG} arrives as {@code FINE}. Setting the level is also
     * what makes the suppliers run at all: unloggable records never format,
     * which is the laziness the weaver preserves and which this incidentally
     * confirms - the assertions below could not pass if the message were built
     * eagerly and discarded.
     */
    @Test
    void theWovenMethodsSayWhatTheyWereToldTo(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("people.json"), PEOPLE_SPEC);

        var records = new ArrayList<LogRecord>();
        var handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        handler.setLevel(Level.ALL);

        var servletLog = Logger.getLogger("io.github.ralfspoeth.xldr.xlet.XldrServlet");
        var registryLog = Logger.getLogger("io.github.ralfspoeth.xldr.xlet.SpecRegistry");
        // null, normally: a logger with no level of its own inherits its
        // parent's, and getLevel() says so by returning nothing. setLevel(null)
        // puts that back. List.of would reject them, which is how this was
        // found
        var servletLevel = servletLog.getLevel();
        var registryLevel = registryLog.getLevel();
        try {
            for (var log : List.of(servletLog, registryLog)) {
                log.setLevel(Level.FINE);
                log.addHandler(handler);
            }

            var servlet = new Testable(Proxies.dataSource(JDBC_URL).dataSource());
            servlet.init(configWith(Map.of(), Map.of("specs", dir.toString())));

            var recorded = new Proxies.Recorded();
            // with a charset, unlike every other post in this class, and for
            // the sake of one assertion below: baseType exists to reduce
            // "text/csv; charset=UTF-8" to "text/csv", and a fixture whose
            // content type is already bare would have it return its argument
            // unchanged - so the assertion would hold without the method
            // doing anything
            servlet.post(Proxies.post("text/csv; charset=UTF-8",
                    Map.of("spec", "people"), TWO_PEOPLE), recorded);
            assertEquals(200, recorded.status(), recorded.body());
        } finally {
            for (var log : List.of(servletLog, registryLog)) {
                log.removeHandler(handler);
            }
            servletLog.setLevel(servletLevel);
            registryLog.setLevel(registryLevel);
        }

        var messages = records.stream().map(LogRecord::getMessage).toList();

        assertAll(
                // the prefix and the weaver's ": ", on the one method that has one
                () -> assertTrue(messages.stream().anyMatch(
                                m -> m.startsWith("configuration: ") && m.contains("inherited(specs)")),
                        () -> "no prefixed configuration record: " + messages),
                // a return value at the end, which is the shape everything shares
                () -> assertTrue(messages.stream().anyMatch(
                                m -> m.contains("nameOf(") && m.contains(") -> people")),
                        () -> "nameOf did not report the spec name it derived: " + messages),
                // the argument and the result differ, which is the whole point
                // of the method and therefore of asserting on both halves
                () -> assertTrue(messages.stream().anyMatch(
                                m -> m.contains("baseType(text/csv; charset=UTF-8)")
                                        && m.endsWith("-> text/csv")),
                        () -> "baseType did not report the reduction it performed: " + messages),
                () -> assertTrue(messages.stream().anyMatch(m -> m.contains("hidden(")),
                        () -> "hidden said nothing about the files it looked at: " + messages));

        // and the one that is entry-only, which is the assertion that would
        // fail if somebody "fixed" it to log its return: a MappingSpec rendered
        // into a log line is a wall of nested selectors on every request
        var get = messages.stream().filter(m -> m.contains(".get(people)")).toList();
        assertFalse(get.isEmpty(), () -> "no record for the spec lookup: " + messages);
        assertTrue(get.stream().noneMatch(m -> m.contains(" -> ")),
                () -> "the spec lookup must be entry-only: " + get);
    }
}
