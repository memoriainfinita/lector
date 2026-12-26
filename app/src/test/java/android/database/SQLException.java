package android.database;

/**
 * La de android.jar no guarda el mensaje en las pruebas de la JVM, y Room lo lee en `@Upsert` para saber
 * si la fila ya existe. Esta tapa a aquella solo en las pruebas.
 */
public class SQLException extends RuntimeException {
    public SQLException() {
    }

    public SQLException(String message) {
        super(message);
    }

    public SQLException(String message, Throwable cause) {
        super(message, cause);
    }
}
