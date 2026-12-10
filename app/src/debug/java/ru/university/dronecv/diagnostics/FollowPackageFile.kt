package ru.university.dronecv.diagnostics

import ru.university.dronecv.follow.*

/** Strict UTF-8 key/value interchange. All measurement records bind the one installation and values. */
internal object FollowPackageFile {
    fun parse(text: String): CalibrationPackage {
        val data = LinkedHashMap<String, String>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isNotEmpty() && !line.startsWith('#')) {
                val split = line.indexOf('=')
                require(split > 0) { "Строка ${index + 1}: требуется key=value" }
                val key = line.substring(0, split).trim()
                val value = line.substring(split + 1).trim()
                require(key.isNotEmpty() && value.isNotEmpty() && data.put(key, value) == null) { "Повтор или пустое значение: $key" }
            }
        }
        fun take(key: String) = requireNotNull(data.remove(key)) { "Отсутствует $key" }
        fun int(key: String) = take(key).toInt()
        fun long(key: String) = take(key).toLong()
        fun number(key: String) = take(key).toDouble().also { require(it.isFinite()) { "Неконечное $key" } }
        fun range(key: String) = AxisRange(number("$key.min"), number("$key.max"))
        val schema = int("schemaVersion")
        val kind = CalibrationKind.valueOf(take("kind"))
        val id = take("id")
        val installation = Installation(take("installation.equipmentModel"), take("installation.firmware"), take("installation.mount"),
            take("installation.cameraId"), take("installation.physicalCameraId"),
            Crop(int("installation.crop.left"), int("installation.crop.top"), int("installation.crop.right"), int("installation.crop.bottom")),
            int("installation.rotation"), number("installation.zoom"), take("installation.geometry"))
        val values = FollowCalibrationValues(range("yaw"), range("pitch"), range("roll"),
            number("gain"), number("lambda"), number("maxSpeed"), number("maxAcceleration"), number("deadEnter"), number("deadExit"),
            take("angleUnit"), take("speedUnit"), take("accelerationUnit"), take("sdkMode"),
            take("focalBit").let { require(it == "true" || it == "false"); it == "true" },
            int("bitrate"), int("txId"), int("rxId"), long("intervalMs"), long("ioTimeoutNs"), long("yawIntervalNs"), long("yawBudgetNs"),
            long("latencyMarginNs"), long("maxMetadataAgeNs"), take("stopCondition"), long("stopMaxNs"), number("stopMaxDegrees"),
            take("gainUnit"), take("lambdaUnit"), take("errorUnit"), StopProtocol.valueOf(take("stopProtocol")))
        val count = int("measurements.count")
        require(count in 1..128) { "Недопустимое число измерений" }
        val records = (0 until count).map { n ->
            val p = "measurement.$n"
            val measurementKind = MeasurementKind.valueOf(take("$p.kind"))
            val method = take("$p.method"); val measuredAt = take("$p.measuredAt")
            val artifact = CalibrationArtifact(take("$p.artifact.uri"), take("$p.artifact.sha256"))
            val sampleCount = int("$p.samples.count")
            require(sampleCount in 0..128)
            val samples = (0 until sampleCount).map { j ->
                val sample = "$p.sample.$j"
                CalibrationSample(CalibrationMetric.valueOf(take("$sample.metric")), number("$sample.observed"), number("$sample.reference"))
            }
            CalibrationMeasurement(measurementKind, installation, values, method, measuredAt, artifact, samples)
        }
        val poseBounds = if (schema == 2) PoseBounds(
            long("pose.maxSensorAgeNs"), number("pose.yawRate"), number("pose.pitchRate"), number("pose.rollRate"),
            number("pose.yawError"), number("pose.pitchError"), number("pose.rollError"),
            CalibrationArtifact(take("pose.artifact.uri"), take("pose.artifact.sha256")), take("pose.conditions")) else null
        require(data.isEmpty()) { "Неизвестные поля: ${data.keys.joinToString()}" }
        return CalibrationPackage(schema, kind, id, installation, values, records, poseBounds)
    }
}
