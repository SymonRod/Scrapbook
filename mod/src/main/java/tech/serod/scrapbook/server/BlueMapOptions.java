package tech.serod.scrapbook.server;

/**
 * Settings of the BlueMap integration (see CONTRACT.md).
 *
 * @param enabled       switch for the whole integration
 * @param label         name of the marker set in the map UI
 * @param defaultHidden the marker set starts switched off in the map UI
 */
public record BlueMapOptions(boolean enabled, String label, boolean defaultHidden) {
    public BlueMapOptions {
        label = label == null || label.isBlank() ? "Scrapbook" : label.strip();
    }
}
