package hope.magic.js.runtime;

import java.util.concurrent.CompletableFuture;

public class AsyncExecutionState {
	public static final ThreadLocal<AsyncExecutionState> CURRENT = new ThreadLocal<>();

	public final JSContext cx;
	public final JSPromise returnPromise;
	private CompletableFuture<Void> currentTurn;

	public AsyncExecutionState(JSContext cx, JSPromise returnPromise, CompletableFuture<Void> initialTurn) {
		this.cx = cx;
		this.returnPromise = returnPromise;
		this.currentTurn = initialTurn;
	}

	/**
	 * Called by the microtask scheduler right before waking this async coroutine
	 * for its next execution turn. Returns the future that completes when the
	 * coroutine next suspends at an await or finishes.
	 */
	public CompletableFuture<Void> prepareNextTurn() {
		CompletableFuture<Void> prev;
		CompletableFuture<Void> next = new CompletableFuture<>();
		synchronized (this) {
			prev = this.currentTurn;
			if (prev == null) {
				this.currentTurn = next;
				return next;
			}
		}
		// Fallback if an external pool invoked onComplete before the suspending thread
		// reached handoffTurn().
		prev.join();
		synchronized (this) {
			this.currentTurn = next;
			return next;
		}
	}

	/**
	 * Hands the execution baton back to the caller/scheduler when suspending at an
	 * await or exiting the async coroutine.
	 */
	public void handoffTurn() {
		CompletableFuture<Void> turn;
		synchronized (this) {
			turn = this.currentTurn;
			this.currentTurn = null;
		}
		if (turn != null) {
			turn.complete(null);
		}
	}
}
