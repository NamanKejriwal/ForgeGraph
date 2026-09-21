/**
 * Command-line entry point and command dispatch ({@code init}, {@code run}, {@code clean},
 * {@code status}, {@code explain}, {@code affected}) and exit codes.
 *
 * <p>Depends on: {@code engine} to do the work and {@code explain} to word the results. It parses arguments,
 * prints, and maps every failure to an exit code; it contains no build logic.
 */
package com.forgegraph.cli;
