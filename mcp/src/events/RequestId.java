/*  Title:      mcp/src/events/RequestId.java

Marks the event field that holds the ID of a client request, so JFR tools can relate
the events of one request.  An annotation that JFR can read at run time must be Java.
*/

package isabelle.mcp.events;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import jdk.jfr.Label;
import jdk.jfr.MetadataDefinition;
import jdk.jfr.Relational;

@MetadataDefinition
@Relational
@Label("Request ID")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface RequestId {}
