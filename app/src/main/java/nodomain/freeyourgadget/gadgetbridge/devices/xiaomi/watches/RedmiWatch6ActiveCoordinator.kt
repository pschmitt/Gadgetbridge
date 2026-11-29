/* Copyright (C) 2026 José Rebelo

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
   along with this program. If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.devices.xiaomi.watches

import android.util.Size
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.devices.DeviceCoordinator
import nodomain.freeyourgadget.gadgetbridge.devices.xiaomi.XiaomiCoordinator
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice
import java.util.regex.Pattern

class RedmiWatch6ActiveCoordinator : XiaomiCoordinator() {
    override fun getDeviceNameResource(): Int {
        return R.string.devicetype_redmi_watch_6_active
    }

    override fun getManufacturer(): String {
        return "Redmi"
    }

    protected override fun getSupportedDeviceName(): Pattern? {
        return Pattern.compile("^REDMI Watch 6 Active [0-9A-F]{4}$", Pattern.CASE_INSENSITIVE)
    }

    override fun getConnectionType(): DeviceCoordinator.ConnectionType {
        // this device likely supports both connection types if we indicate
        // that we are an iOS device in the final auth step
        return DeviceCoordinator.ConnectionType.BT_CLASSIC
    }

    override fun getDefaultIconResource(): Int {
        return R.drawable.ic_device_amazfit_bip
    }

    override fun getWorldClocksSlotCount(): Int {
        return 20
    }

    override fun getContactsSlotCount(device: GBDevice): Int {
        return 10
    }

    override fun getDeviceKind(device: GBDevice): DeviceCoordinator.DeviceKind {
        return DeviceCoordinator.DeviceKind.WATCH
    }

    override fun getScreenSize(): Size {
        return Size(390, 450)
    }
}
