package sweetgirl.croissant.imagesync.dto;

public enum ImageSyncTarget {
	MENU("menu_image_file", "menu_id", "menus", 2),
	STORE("store_image_file", "store_id", "stores", 5);

	private final String table;
	private final String column;
	private final String folder;
	private final int limit;

	ImageSyncTarget(String table, String column, String folder, int limit) {
		this.table = table;
		this.column = column;
		this.folder = folder;
		this.limit = limit;
	}

	public String table() {
		return table;
	}

	public String column() {
		return column;
	}

	public String folder() {
		return folder;
	}

	public int limit() {
		return limit;
	}
}
