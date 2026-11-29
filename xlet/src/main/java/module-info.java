import org.jspecify.annotations.NullMarked;

/**
 * An xldr front end for a servlet container: one input per request, loaded through
 * a spec the deployment carries.
 * <p>
 * Nothing here is discovered as a service and nothing is provided as one. The
 * adapters are, but that lookup happens inside {@code ia} - so a deployment names
 * its adapters by putting them on the module path and this module needs no
 * {@code uses} of its own.
 */
@NullMarked
module io.github.ralfspoeth.xldr.xlet {
    // null specs
    requires static org.jspecify;

    // the @Log annotations, which the weaver strips from the class files after
    // reading them - so nothing of log-api is referenced at run time and this
    // module asks a consumer for nothing. `requires static` says exactly that
    requires static io.github.ralfspoeth.log.api;

    // supplied by the container, hence provided scope in the pom
    requires jakarta.servlet;

    // ldr brings ia, which brings spec, and java.sql with it
    requires io.github.ralfspoeth.xldr.ia;
    requires io.github.ralfspoeth.xldr.ldr;

    // the DataSource comes from the container's directory
    requires java.naming;

    // the statistics are an MXBean, as in the file server: no dependency, and a
    // Prometheus JMX exporter reads it without either side knowing about the other
    requires java.management;

    exports io.github.ralfspoeth.xldr.xlet;

    uses io.github.ralfspoeth.xldr.ia.InputAdapterFactory;
}
