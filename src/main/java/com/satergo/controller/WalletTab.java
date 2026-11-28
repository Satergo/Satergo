package com.satergo.controller;

public interface WalletTab {

	/**
	 * Called when the wallet tab is changed to something else
	 */
	default void cleanup() {}

	/**
	 * Called when the wallet page is closed or recreated (such as on logout or language change)
	 */
	default void dispose() {}
}
