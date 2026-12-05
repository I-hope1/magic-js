package hope.magic.js.runtime;

/**
 * Controlled host-side exception wrapping JVM VerifyError / ClassFormatError from generated JS bytecode.
 * Intentionally NOT a JSOps.JSException so guest script try/catch cannot silently swallow compiler bugs.
 */
public class JSBytecodeVerificationException extends RuntimeException {
	public final String generatedClassName;

	public JSBytecodeVerificationException(String generatedClassName, LinkageError cause) {
		super("Internal bytecode verification failed for " + generatedClassName + ": "
			+ cause.getClass().getSimpleName() + ": " + cause.getMessage(), cause);
		this.generatedClassName = generatedClassName;
	}
}
