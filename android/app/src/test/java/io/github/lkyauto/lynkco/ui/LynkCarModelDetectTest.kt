package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.protocol.DirectVehicleInfo
import io.github.lkyauto.lynkco.protocol.GricVehicleSummary
import io.github.lkyauto.lynkco.protocol.VehicleSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LynkCarModelDetectTest {

    @Test
    fun powertrainAndSeatingDigitsDoNotHijackExplicitModelCodes() {
        assertEquals(LynkCarModel.M08, detectCarModel("领克08 EM-P 1.5TD 3DHT"))
        assertEquals(LynkCarModel.M08, detectCarModel("领克08 3挡DHT"))
        assertEquals(LynkCarModel.M01, detectCarModel("领克01 1.5TD"))
        assertEquals(LynkCarModel.M07, detectCarModel("全新07EM-P"))
        assertEquals(LynkCarModel.M03, detectCarModel("03冠军版Pro"))
        assertEquals(LynkCarModel.M900, detectCarModel("2025款 领克900 2.0T 6座"))
        assertEquals(LynkCarModel.M09, detectCarModel("2024款 领克09 EM-P 2.0T 7座"))
        assertEquals(LynkCarModel.M05, detectCarModel("领克05+ 2.0TD 8AT"))
    }

    @Test
    fun allTenModelsAndSeriesAliasesResolveAccurately() {
        assertEquals(
            listOf("01", "02", "03", "05", "06", "07", "08", "09", "10", "900"),
            LynkCarModel.entries.map { it.code }
        )
        assertEquals(LynkCarModel.M01, detectCarModel("领克01 EM-P"))
        assertEquals(LynkCarModel.M02, detectCarModel("领克02 1.5TD 耀Pro"))
        assertEquals(LynkCarModel.M02, detectCarModel("领克02 Hatchback Pro"))
        assertEquals(LynkCarModel.M02, detectCarModel("领克Z20 530后驱Max"))
        assertEquals(LynkCarModel.M03, detectCarModel("2018款 领克03 1.5TD 劲Pro版"))
        assertEquals(LynkCarModel.M05, detectCarModel("领克05 2.0TD 四驱"))
        assertEquals(LynkCarModel.M06, detectCarModel("领克06 Remix 1.5TD"))
        assertEquals(LynkCarModel.M06, detectCarModel("领克06 EM-P"))
        assertEquals(LynkCarModel.M07, detectCarModel("2024款 领克07 EM-P 126长续航Ultra"))
        assertEquals(LynkCarModel.M08, detectCarModel("领克08 EM-P 245超长续航Halo"))
        assertEquals(LynkCarModel.M09, detectCarModel("领克09 EM-P 远航版"))
        assertEquals(LynkCarModel.M10, detectCarModel("领克10 EM-P"))
        assertEquals(LynkCarModel.M10, detectCarModel("领克Z10 2024款"))
        assertEquals(LynkCarModel.M900, detectCarModel("领克900 2.0T 探索版"))
        // "10月" must not hijack to M10
        assertEquals(LynkCarModel.M07, detectCarModel("领克07 10月特别版"))
    }

    @Test
    fun allTenModelsBuildSideAndOverheadVectorCachesWithoutErrors() {
        for (model in LynkCarModel.entries) {
            val side = LynkCarVectorCache.sideVector(model)
            assertEquals(model, side.model)
            assertTrue("${model.code} bodyLayers should be non-empty", side.bodyLayers.isNotEmpty())
            assertTrue("${model.code} trunkLayers should be non-empty", side.trunkLayers.isNotEmpty())
            if (model.isPhev) {
                assertNotNull("${model.code} PHEV/EM-P should define chargePos", side.chargePos)
            }
            val overhead = LynkCarVectorCache.overheadVector(model)
            assertEquals(model.isSuv, overhead.isSuv)
            assertEquals(4, overhead.doors.size)
            assertEquals(4, overhead.tireSlots.size)
        }
    }

    @Test
    fun extractBoundVehicleOptionsAndSelectedVinSwitchingWorkCleanly() {
        assertTrue(extractBoundVehicleOptions(null).isEmpty())

        val singleSnapshot = VehicleSnapshot(
            ok = true,
            vehicles = listOf(
                DirectVehicleInfo(
                    vin = "L6T79TEST00000001",
                    vinMasked = "L6T79****0001",
                    vehicleTypeName = "07",
                    itemName = "全新07EM-P"
                )
            ),
            gricVehicles = listOf(
                GricVehicleSummary(
                    vin = "l6t79test00000001",
                    vinMasked = "L6T79****0001",
                    modelName = "领克07 EM-P"
                )
            )
        )
        val singleOpts = extractBoundVehicleOptions(singleSnapshot)
        assertEquals(1, singleOpts.size)
        assertEquals(LynkCarModel.M07, detectCarModel(singleSnapshot, selectedVin = "", overrideCode = ""))

        val multiSnapshot = VehicleSnapshot(
            ok = true,
            vehicles = listOf(
                DirectVehicleInfo(
                    vin = "L6T79TEST00000001",
                    vinMasked = "L6T79****0001",
                    vehicleTypeName = "07",
                    itemName = "全新07EM-P"
                ),
                DirectVehicleInfo(
                    vin = "L6T78TEST00000002",
                    vinMasked = "L6T78****0002",
                    vehicleTypeName = "03冠军版Pro"
                )
            ),
            gricVehicles = listOf(
                GricVehicleSummary(
                    vin = "L6T79TEST00000001",
                    modelName = "领克07 EM-P"
                ),
                GricVehicleSummary(
                    vin = "L6T78TEST00000002",
                    modelName = "领克03 冠军版 Pro"
                )
            )
        )
        val multiOpts = extractBoundVehicleOptions(multiSnapshot)
        assertEquals(2, multiOpts.size)
        assertEquals(LynkCarModel.M07, detectCarModel(multiSnapshot, selectedVin = "L6T79TEST00000001"))
        assertEquals(LynkCarModel.M03, detectCarModel(multiSnapshot, selectedVin = "L6T78TEST00000002"))
        // Manual override still takes precedence over selected bound VIN
        assertEquals(LynkCarModel.M900, detectCarModel(multiSnapshot, selectedVin = "L6T78TEST00000002", overrideCode = "900"))
    }

    @Test
    fun overrideCodeTakesPrecedenceOverVehicleModelName() {
        assertEquals(LynkCarModel.M03, detectCarModel("领克08 EM-P 1.5TD 3DHT", overrideCode = "03"))
        assertEquals(LynkCarModel.M01, detectCarModel("全新07EM-P", overrideCode = "M01"))
        assertEquals(LynkCarModel.M10, detectCarModel("03冠军版Pro", overrideCode = "10"))
        assertEquals(LynkCarModel.M900, detectCarModel("03冠军版Pro", overrideCode = "900"))
    }
}
