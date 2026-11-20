/*  Copyright (C) 2026 joaovitoriasilva

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.database.schema;

import android.database.sqlite.SQLiteDatabase;

import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.database.DBUpdateScript;
import nodomain.freeyourgadget.gadgetbridge.entities.WorkoutUploadDao;

/**
 * Endurain media ids are UUIDs from 0.21, so the integer PHOTO_MEDIA_ID column of a workout
 * upload is replaced by the text REMOTE_PHOTO_MEDIA_ID. The ids already stored are copied over,
 * since they still name their media on a server up to 0.20. The old column is left in place and
 * no longer read.
 */
public class GadgetbridgeUpdate_164 implements DBUpdateScript {
    private static final String OLD_PHOTO_MEDIA_ID = "PHOTO_MEDIA_ID";

    @Override
    public void upgradeSchema(final SQLiteDatabase db) {
        final String table = WorkoutUploadDao.TABLENAME;
        final String column = WorkoutUploadDao.Properties.RemotePhotoMediaId.columnName;
        DBHelper.addColumnIfNotExist(table, column, "TEXT", db);
        // A table created by this version never had the old column.
        if (DBHelper.existsColumn(table, OLD_PHOTO_MEDIA_ID, db)) {
            db.execSQL("UPDATE \"" + table + "\" SET \"" + column + "\" = CAST(\"" + OLD_PHOTO_MEDIA_ID
                    + "\" AS TEXT) WHERE \"" + OLD_PHOTO_MEDIA_ID + "\" IS NOT NULL AND \"" + column + "\" IS NULL");
        }
    }

    @Override
    public void downgradeSchema(final SQLiteDatabase db) {
    }
}
