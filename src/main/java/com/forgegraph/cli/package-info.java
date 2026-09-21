/**
 * Command-line entry point and command dispatch ({@code init}, {@code run}, {@code clean},
 * {@code status}, {@code explain}, {@code affected}) and exit codes.
 *
 * <p>Depends on: {@code engine} to do the work and {@code explain} to word the results. It also names the
 * exception types of {@code config}, {@code graph}, {@code scan} and {@code exec} in order to map them to exit
 * codes, and hands the {@code plan} type the engine returns straight on to the explainer. It parses arguments,
 * prints, and maps every failure to an exit code; it contains no build logic.
 */
package com.forgegraph.cli;
