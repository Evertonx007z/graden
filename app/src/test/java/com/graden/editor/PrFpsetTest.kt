package com.graden.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class PrFpsetTest {
    @Test fun parsesMotionOpacityCropAndReportsIgnored() {
        val result = PrFpset.parse(SAMPLE.toByteArray())
        assertEquals(1, result.presets.size)
        assertTrue(result.skipped.isEmpty())
        val p = result.presets.single()
        assertEquals("Zooms ▸ Zoom Blur", p.name)
        assertEquals("Motion · Opacity · Crop · Offset · Transform", p.summary)
        assertEquals(
            listOf("Gaussian Blur", "Offset: wrap", "Transform: Shutter Angle animado"),
            p.ignored,
        )
        assertEquals(TransformPreset.ANCHOR_IN, p.anchorMode)
        assertEquals(500_000L, p.durationUs)
        assertEquals(2, p.keys.size)
        assertEquals(1f, p.keys[0].scale, 1e-4f)
        assertEquals(1.15f, p.keys[1].scale, 1e-4f)
        assertEquals(0f, p.keys[0].opacity, 1e-4f)
        assertEquals(1f, p.keys[1].opacity, 1e-4f)
        // Offset centre 1.5 slides the picture one frame left; Motion's 115% magnifies it.
        assertEquals(-1.15f, p.keys[1].x, 1e-3f)
        // Animated shutter angle 359°→0° becomes the widest opening as the tune.
        assertEquals(359f / 360f, p.blur.tune, 1e-4f)
        assertNotNull(p.keys[0].scaleCurve)
        assertEquals(0.10f, p.tf.cropL, 1e-4f)
        assertEquals(0.05f, p.tf.cropT, 1e-4f)

        val clip = Clip(id = 1L, assetId = 1, inUs = 2_000_000L, outUs = 6_000_000L)
        val applied = p.applyTo(clip)
        assertEquals(listOf(2_000_000L, 2_500_000L), applied.keys.map { it.srcUs })
        assertEquals(0.10f, applied.tf.cropL, 1e-4f)
        assertEquals(1f, applied.opacity, 1e-4f)
    }

    @Test fun parsesGzip() {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(SAMPLE.toByteArray()) }
        val result = PrFpset.parse(out.toByteArray())
        assertEquals("Zooms ▸ Zoom Blur", result.presets.single().name)
    }

    @Test fun anchorOutAndCropOnly() {
        val preset = TransformPreset(
            name = "Out",
            tf = Tf(cropL = 0.1f),
            keys = listOf(Key(0L, scale = 1f), Key(500_000L, scale = 1.2f)),
            blur = MotionBlur(),
            hasCrop = true,
            durationUs = 500_000L,
            anchorMode = TransformPreset.ANCHOR_OUT,
            imported = true,
        )
        val clip = Clip(id = 1L, assetId = 1, inUs = 2_000_000L, outUs = 6_000_000L)
        assertEquals(listOf(5_500_000L, 6_000_000L), preset.applyTo(clip).keys.map { it.srcUs })

        val cropOnly = preset.copy(hasTransform = false, keys = emptyList(), durationUs = 0L)
        val placed = clip.copy(
            tf = Tf(x = 0.2f, scale = 1.4f),
            opacity = 0.7f,
            keys = listOf(Key(2_000_000L, x = 0.2f, scale = 1.4f, opacity = 0.5f)),
        )
        val applied = cropOnly.applyTo(placed)
        assertEquals(0.2f, applied.tf.x, 1e-4f)
        assertEquals(0.1f, applied.tf.cropL, 1e-4f)
        assertEquals(0.7f, applied.opacity, 1e-4f)
        assertEquals(0.5f, applied.keys.single().opacity, 1e-4f)
    }

    @Test fun legacyPresetKeepsCropAndOpacity() {
        val old = TransformPreset.fromJson(
            org.json.JSONObject(
                """{"n":"Old","x":0.1,"y":0,"s":1.2,"r":0,"px":0.5,"py":0.5,""" +
                    """"k":[[0,0.1,0,1.2,0,0.5,1],[1000000,0.1,0,1.3,0,0.6,1]],"bt":0,"bp":true,"bs":true,"br":true}"""
            )
        )
        val clip = Clip(
            id = 1L, assetId = 1, inUs = 0L, outUs = 4_000_000L,
            tf = Tf(cropL = 0.2f), opacity = 0.7f,
        )
        val applied = old.applyTo(clip)
        assertEquals(0.2f, applied.tf.cropL, 1e-4f)
        assertEquals(0.7f, applied.opacity, 1e-4f)
        assertEquals(0.5f, applied.keys.first().opacity, 1e-4f)
        assertEquals(listOf(0L, 4_000_000L), applied.keys.map { it.srcUs })
    }

    @Test fun parsesMainPresetMirrorsAndSampling() {
        val result = PrFpset.parse(MAIN_SAMPLE.toByteArray())
        assertTrue(result.skipped.isEmpty())
        val p = result.presets.single()
        assertEquals("1. Main Preset", p.name)
        assertEquals("Transform · Mirror ×4", p.summary)
        assertTrue(p.ignored.isEmpty())
        assertEquals(0.334f, p.tf.scale, 1e-4f)
        assertTrue(p.hasMirror)
        assertEquals(4, p.mirrors.size)
        // The static 33.4% Transform sits before the Mirrors, so their lines land on the
        // picture's own edges in image space, not at 1/3 and 2/3 of the frame.
        assertTrue(p.mirrors.all { it.imageSpace })
        assertEquals(1f, p.mirrors[0].cy, 0.01f)
        assertEquals(0f, p.mirrors[1].cx, 0.01f)
        assertEquals(1f, p.mirrors[2].cx, 0.01f)
        assertEquals(0f, p.mirrors[3].cy, 0.01f)
        assertEquals(90f, p.mirrors[0].angle, 1e-4f)
        assertEquals(-90f, p.mirrors[3].angle, 1e-4f)
    }

    @Test fun applyingPresetsKeepsAdjustmentLengthAndMirrors() {
        val grid = FrameGrid(30f)
        val start = grid.us(30)
        val duration = grid.us(38) - start
        val clip = Clip(
            id = 7L, assetId = ADJUSTMENT_ASSET, inUs = 0L, outUs = duration,
            startUs = start, adjustment = true,
        )
        val main = PrFpset.parse(MAIN_SAMPLE.toByteArray()).presets.single().applyTo(clip)
        assertEquals(start, main.startUs)
        assertEquals(duration, main.durationUs)
        assertEquals(8L, grid.frames(main.durationUs))
        assertEquals(4, main.mirrors.size)

        // A transition preset without Mirror stretches to the layer the user made and
        // leaves the Main Preset's mirrors in place.
        val transition = TransformPreset(
            name = "Shake",
            tf = Tf(scale = 3f),
            keys = listOf(Key(0L, scale = 3f), Key(266_667L, scale = 3f)),
            blur = MotionBlur(),
            opacity = 1f,
            hasOpacity = true,
            durationUs = 266_667L,
            anchorMode = TransformPreset.ANCHOR_SCALE,
            imported = true,
        )
        val applied = transition.applyTo(main)
        assertEquals(start, applied.startUs)
        assertEquals(duration, applied.durationUs)
        assertEquals(listOf(0L, duration), applied.keys.map { it.srcUs })
        assertEquals(3f, applied.keys.first().scale, 1e-4f)
        assertEquals(main.mirrors, applied.mirrors)
    }

    @Test fun presetJsonRoundTripsMirrors() {
        val preset = TransformPreset(
            name = "Main",
            tf = Tf(scale = 0.334f),
            keys = emptyList(),
            blur = MotionBlur(),
            mirrors = listOf(Mirror(1f, 0.6657407f, 90f), Mirror(0.3333333f, 0.5f, 180f)),
            hasMirror = true,
            imported = true,
        )
        val back = TransformPreset.fromJson(preset.toJson())
        assertTrue(back.hasMirror)
        assertEquals(preset.mirrors, back.mirrors)
    }

    @Test fun frameGridKeepsExactFrameSpans() {
        val grid = FrameGrid(30f)
        assertEquals(266_666L, grid.us(8) - grid.us(0))
        assertEquals(266_667L, grid.us(9) - grid.us(1))
        assertEquals(8L, grid.frames(grid.us(9) - grid.us(1)))
        assertEquals(grid.us(9), grid.snap(grid.us(9) + 1_000L))
        val ntsc = FrameGrid(29.97f)
        assertEquals(33_366L, ntsc.us(1))
        assertEquals(266_933L, ntsc.us(8))
        assertEquals(8L, ntsc.frames(ntsc.us(8)))
    }

    @Test fun shutterTapsClusterEitherSideOfAPositionJump() {
        // Slide DOWN's shape on a 16-frame layer at 30 fps: y slides to -1.14, jumps to
        // +0.92 at the cut (frame 8), then settles. The shutter taps at the cut must sit
        // near the two sides, not sweep through the middle.
        val grid = FrameGrid(30f)
        val clip = Clip(
            id = 1L, assetId = ADJUSTMENT_ASSET, inUs = 0L, outUs = grid.us(16),
            adjustment = true,
            keys = listOf(
                Key(0L, y = 0f, scale = 3f),
                Key(grid.us(8) - 7_000L, y = -1.1417f, scale = 3f),
                Key(grid.us(8), y = 0.9213f, scale = 3f),
                Key(grid.us(16), y = 0f, scale = 3f),
            ),
            motionBlur = MotionBlur(tune = 1f),
        )
        val taps = clip.shutterTaps(grid.us(8), grid.us(1))!!
        assertEquals(8, taps.size / 6)
        val ys = (0 until 8).map { taps[it * 6 + 1] }
        assertTrue(ys.take(3).all { it < -0.9f })
        assertTrue(ys.takeLast(3).all { it > 0.7f })
    }

    @Test fun skewRoundTripsThroughKeyAndPresetJson() {
        val key = Key(100_000L, skew = -12f, skewAxis = 30f)
        val back = Key.fromJson(key.toJson())
        assertEquals(-12f, back.skew, 1e-4f)
        assertEquals(30f, back.skewAxis, 1e-4f)
        val preset = TransformPreset(
            name = "Skew", tf = Tf(skew = 8f, skewAxis = -45f),
            keys = listOf(key), blur = MotionBlur(), imported = true,
        )
        val restored = TransformPreset.fromJson(preset.toJson())
        assertEquals(8f, restored.tf.skew, 1e-4f)
        assertEquals(-45f, restored.tf.skewAxis, 1e-4f)
        assertEquals(-12f, restored.keys.single().skew, 1e-4f)
    }

    private companion object {
        // One preset in a Zooms bin: Motion zoom 100→115 with bezier timing, Opacity 0→100,
        // static Crop, a Gaussian Blur this build must report as ignored, an Offset slide and
        // a Transform with animated shutter angle, as in real transition packs. Anchor in, 0.5s.
        val SAMPLE = """
            <PremiereData>
              <Tree ObjectID="1"><RootBin ObjectRef="2"/></Tree>
              <BinTreeItem ObjectID="2">
                <TreeItemBase><Name>Root</Name></TreeItemBase>
                <Items><Item ObjectRef="3"/></Items>
              </BinTreeItem>
              <BinTreeItem ObjectID="3">
                <TreeItemBase><Name>Presets</Name></TreeItemBase>
                <Items><Item ObjectRef="4"/></Items>
              </BinTreeItem>
              <BinTreeItem ObjectID="4">
                <TreeItemBase><Name>Zooms</Name></TreeItemBase>
                <Items><Item ObjectRef="5"/></Items>
              </BinTreeItem>
              <TreeItem ObjectID="5">
                <TreeItemBase><Name>Zoom Blur</Name><Data ObjectRef="6"/></TreeItemBase>
              </TreeItem>
              <FilterPresetItem ObjectID="6">
                <FilterPresets>
                  <FilterPreset ObjectRef="10"/>
                  <FilterPreset ObjectRef="11"/>
                  <FilterPreset ObjectRef="12"/>
                  <FilterPreset ObjectRef="13"/>
                  <FilterPreset ObjectRef="14"/>
                  <FilterPreset ObjectRef="15"/>
                </FilterPresets>
              </FilterPresetItem>

              <FilterPreset ObjectID="10">
                <Type>1</Type>
                <AnchorInPoint>254016000000</AnchorInPoint>
                <AnchorOutPoint>381024000000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Motion</FilterMatchName>
                <Component ObjectRef="20"/>
              </FilterPreset>
              <FilterPreset ObjectID="11">
                <Type>1</Type>
                <AnchorInPoint>254016000000</AnchorInPoint>
                <AnchorOutPoint>381024000000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Opacity</FilterMatchName>
                <Component ObjectRef="21"/>
              </FilterPreset>
              <FilterPreset ObjectID="12">
                <Type>1</Type>
                <AnchorInPoint>254016000000</AnchorInPoint>
                <AnchorOutPoint>381024000000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE AECrop</FilterMatchName>
                <Component ObjectRef="22"/>
              </FilterPreset>
              <FilterPreset ObjectID="13">
                <Type>1</Type>
                <AnchorInPoint>254016000000</AnchorInPoint>
                <AnchorOutPoint>381024000000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Gaussian Blur 2</FilterMatchName>
                <Component ObjectRef="23"/>
              </FilterPreset>

              <FilterPreset ObjectID="14">
                <Type>1</Type>
                <AnchorInPoint>254016000000</AnchorInPoint>
                <AnchorOutPoint>381024000000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Offset</FilterMatchName>
                <Component ObjectRef="24"/>
              </FilterPreset>
              <FilterPreset ObjectID="15">
                <Type>1</Type>
                <AnchorInPoint>254016000000</AnchorInPoint>
                <AnchorOutPoint>381024000000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Geometry</FilterMatchName>
                <Component ObjectRef="25"/>
              </FilterPreset>

              <VideoFilterComponent ObjectID="20">
                <DisplayName>Motion</DisplayName><Bypass>false</Bypass>
                <Params>
                  <Param Index="0" ObjectRef="30"/>
                  <Param Index="1" ObjectRef="31"/>
                  <Param Index="2" ObjectRef="32"/>
                  <Param Index="3" ObjectRef="33"/>
                  <Param Index="4" ObjectRef="34"/>
                  <Param Index="5" ObjectRef="35"/>
                  <Param Index="6" ObjectRef="36"/>
                </Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="21">
                <DisplayName>Opacity</DisplayName><Bypass>false</Bypass>
                <Params>
                  <Param Index="0" ObjectRef="40"/>
                  <Param Index="1" ObjectRef="41"/>
                </Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="22">
                <DisplayName>Crop</DisplayName><Bypass>false</Bypass>
                <Params>
                  <Param Index="0" ObjectRef="50"/>
                  <Param Index="1" ObjectRef="51"/>
                  <Param Index="2" ObjectRef="52"/>
                  <Param Index="3" ObjectRef="53"/>
                  <Param Index="4" ObjectRef="54"/>
                  <Param Index="5" ObjectRef="55"/>
                </Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="23">
                <DisplayName>Gaussian Blur</DisplayName><Bypass>false</Bypass>
                <Params><Param Index="0" ObjectRef="60"/></Params>
              </VideoFilterComponent>

              <VideoFilterComponent ObjectID="24">
                <DisplayName>Offset</DisplayName><Bypass>false</Bypass>
                <Params>
                  <Param Index="0" ObjectRef="70"/>
                  <Param Index="1" ObjectRef="71"/>
                </Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="25">
                <DisplayName>Transform</DisplayName><Bypass>false</Bypass>
                <Params>
                  <Param Index="0" ObjectRef="80"/>
                  <Param Index="1" ObjectRef="81"/>
                  <Param Index="2" ObjectRef="82"/>
                  <Param Index="3" ObjectRef="83"/>
                  <Param Index="4" ObjectRef="84"/>
                  <Param Index="5" ObjectRef="85"/>
                  <Param Index="6" ObjectRef="86"/>
                  <Param Index="7" ObjectRef="87"/>
                  <Param Index="8" ObjectRef="88"/>
                  <Param Index="9" ObjectRef="89"/>
                  <Param Index="10" ObjectRef="90"/>
                </Params>
              </VideoFilterComponent>

              <Param ObjectID="30"><ParameterID>1</ParameterID><Name>Position</Name>
                <CurrentValue>0.5:0.5</CurrentValue><StartKeyframe>0,0.5:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="31"><ParameterID>2</ParameterID><Name>Scale</Name>
                <CurrentValue>100</CurrentValue><StartKeyframe>0,100,0,0,0,0.333,0,0.333</StartKeyframe>
                <Keyframes>254016000000,100,5,0,0,0.42,0,0.58;381024000000,115,5,0,0,0.42,0,0.58</Keyframes></Param>
              <Param ObjectID="32"><ParameterID>3</ParameterID><Name>Scale Width</Name>
                <CurrentValue>100</CurrentValue><StartKeyframe>0,100,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="33"><ParameterID>4</ParameterID><Name>Uniform Scale</Name>
                <CurrentValue>true</CurrentValue><StartKeyframe>0,true,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="34"><ParameterID>5</ParameterID><Name>Rotation</Name>
                <CurrentValue>-2</CurrentValue><StartKeyframe>0,-2,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="35"><ParameterID>6</ParameterID><Name>Anchor Point</Name>
                <CurrentValue>0.5:0.5</CurrentValue><StartKeyframe>0,0.5:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="36"><ParameterID>7</ParameterID><Name>Anti-flicker Filter</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>

              <Param ObjectID="40"><ParameterID>1</ParameterID><Name>Opacity</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe>
                <Keyframes>254016000000,0,0,0,0,0.333,0,0.333;381024000000,100,0,0,0,0.333,0,0.333</Keyframes></Param>
              <Param ObjectID="41"><ParameterID>2</ParameterID><Name>Blend Mode</Name>
                <CurrentValue>18</CurrentValue><StartKeyframe>0,18,0,0,0,0.333,0,0.333</StartKeyframe></Param>

              <Param ObjectID="50"><ParameterID>1</ParameterID><Name>Left</Name>
                <CurrentValue>10</CurrentValue><StartKeyframe>0,10,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="51"><ParameterID>2</ParameterID><Name>Top</Name>
                <CurrentValue>5</CurrentValue><StartKeyframe>0,5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="52"><ParameterID>3</ParameterID><Name>Right</Name>
                <CurrentValue>10</CurrentValue><StartKeyframe>0,10,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="53"><ParameterID>4</ParameterID><Name>Bottom</Name>
                <CurrentValue>5</CurrentValue><StartKeyframe>0,5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="54"><ParameterID>5</ParameterID><Name>Zoom</Name>
                <CurrentValue>false</CurrentValue><StartKeyframe>0,false,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="55"><ParameterID>6</ParameterID><Name>Edge Feather</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>

              <Param ObjectID="60"><ParameterID>1</ParameterID><Name>Blurriness</Name>
                <CurrentValue>20</CurrentValue><StartKeyframe>0,20,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="70"><ParameterID>1</ParameterID><Name>Shift Center To</Name>
                <CurrentValue>0.5:0.5</CurrentValue><StartKeyframe>0,0.5:0.5,0,0,0,0.333,0,0.333</StartKeyframe>
                <Keyframes>254016000000,0.5:0.5,0,0,0,0.333,0,0.333;381024000000,1.5:0.5,0,0,0,0.333,0,0.333</Keyframes></Param>
              <Param ObjectID="71"><ParameterID>2</ParameterID><Name>Blend With Original</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>

              <Param ObjectID="80"><ParameterID>1</ParameterID><Name>Anchor Point</Name>
                <CurrentValue>0.5:0.5</CurrentValue><StartKeyframe>0,0.5:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="81"><ParameterID>2</ParameterID><Name>Position</Name>
                <CurrentValue>0.5:0.5</CurrentValue><StartKeyframe>0,0.5:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="82"><ParameterID>11</ParameterID><Name></Name>
                <CurrentValue>true</CurrentValue><StartKeyframe>0,true,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="83"><ParameterID>3</ParameterID><Name>Scale Height</Name>
                <CurrentValue>100</CurrentValue><StartKeyframe>0,100,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="84"><ParameterID>4</ParameterID><Name>Scale Width</Name>
                <CurrentValue>100</CurrentValue><StartKeyframe>0,100,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="85"><ParameterID>5</ParameterID><Name>Skew</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="86"><ParameterID>6</ParameterID><Name>Skew Axis</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="87"><ParameterID>7</ParameterID><Name>Rotation</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="88"><ParameterID>8</ParameterID><Name>Opacity</Name>
                <CurrentValue>100</CurrentValue><StartKeyframe>0,100,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="89"><ParameterID>9</ParameterID><Name></Name>
                <CurrentValue>false</CurrentValue><StartKeyframe>0,false,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="90"><ParameterID>10</ParameterID><Name>Shutter Angle</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe>
                <Keyframes>254016000000,359,0,0,0,0.333,0,0.333;381024000000,0,0,0,0,0.333,0,0.333</Keyframes></Param>
            </PremiereData>
        """.trimIndent()

        // The Finzar base layer: Transform at 33.4% (uniform, Sampling present) plus the
        // four Mirror effects that fill the frame around the shrunken picture.
        val MAIN_SAMPLE = """
            <PremiereData>
              <Tree ObjectID="1"><RootBin ObjectRef="2"/></Tree>
              <BinTreeItem ObjectID="2">
                <TreeItemBase><Name>Root</Name></TreeItemBase>
                <Items><Item ObjectRef="3"/></Items>
              </BinTreeItem>
              <BinTreeItem ObjectID="3">
                <TreeItemBase><Name>Presets</Name></TreeItemBase>
                <Items><Item ObjectRef="4"/></Items>
              </BinTreeItem>
              <TreeItem ObjectID="4">
                <TreeItemBase><Name>1. Main Preset</Name><Data ObjectRef="5"/></TreeItemBase>
              </TreeItem>
              <FilterPresetItem ObjectID="5">
                <FilterPresets>
                  <FilterPreset ObjectRef="10"/>
                  <FilterPreset ObjectRef="11"/>
                  <FilterPreset ObjectRef="12"/>
                  <FilterPreset ObjectRef="13"/>
                  <FilterPreset ObjectRef="14"/>
                </FilterPresets>
              </FilterPresetItem>

              <FilterPreset ObjectID="10">
                <Type>0</Type>
                <AnchorInPoint>0</AnchorInPoint>
                <AnchorOutPoint>33784128000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Geometry2</FilterMatchName>
                <Component ObjectRef="20"/>
              </FilterPreset>
              <FilterPreset ObjectID="11">
                <Type>0</Type><AnchorInPoint>0</AnchorInPoint><AnchorOutPoint>33784128000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Mirror</FilterMatchName><Component ObjectRef="21"/>
              </FilterPreset>
              <FilterPreset ObjectID="12">
                <Type>0</Type><AnchorInPoint>0</AnchorInPoint><AnchorOutPoint>33784128000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Mirror</FilterMatchName><Component ObjectRef="22"/>
              </FilterPreset>
              <FilterPreset ObjectID="13">
                <Type>0</Type><AnchorInPoint>0</AnchorInPoint><AnchorOutPoint>33784128000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Mirror</FilterMatchName><Component ObjectRef="23"/>
              </FilterPreset>
              <FilterPreset ObjectID="14">
                <Type>0</Type><AnchorInPoint>0</AnchorInPoint><AnchorOutPoint>33784128000</AnchorOutPoint>
                <FilterMatchName>AE.ADBE Mirror</FilterMatchName><Component ObjectRef="24"/>
              </FilterPreset>

              <VideoFilterComponent ObjectID="20">
                <DisplayName>Transform</DisplayName><Bypass>false</Bypass>
                <Params>
                  <Param Index="0" ObjectRef="30"/><Param Index="1" ObjectRef="31"/>
                  <Param Index="2" ObjectRef="32"/><Param Index="3" ObjectRef="33"/>
                  <Param Index="4" ObjectRef="34"/><Param Index="5" ObjectRef="35"/>
                  <Param Index="6" ObjectRef="36"/><Param Index="7" ObjectRef="37"/>
                  <Param Index="8" ObjectRef="38"/><Param Index="9" ObjectRef="39"/>
                  <Param Index="10" ObjectRef="40"/><Param Index="11" ObjectRef="41"/>
                </Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="21">
                <DisplayName>Mirror</DisplayName><Bypass>false</Bypass>
                <Params><Param Index="0" ObjectRef="50"/><Param Index="1" ObjectRef="51"/></Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="22">
                <DisplayName>Mirror</DisplayName><Bypass>false</Bypass>
                <Params><Param Index="0" ObjectRef="52"/><Param Index="1" ObjectRef="53"/></Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="23">
                <DisplayName>Mirror</DisplayName><Bypass>false</Bypass>
                <Params><Param Index="0" ObjectRef="54"/><Param Index="1" ObjectRef="55"/></Params>
              </VideoFilterComponent>
              <VideoFilterComponent ObjectID="24">
                <DisplayName>Mirror</DisplayName><Bypass>false</Bypass>
                <Params><Param Index="0" ObjectRef="56"/><Param Index="1" ObjectRef="57"/></Params>
              </VideoFilterComponent>

              <Param ObjectID="30"><ParameterID>1</ParameterID><Name>Anchor Point</Name>
                <CurrentValue>0.5:0.5</CurrentValue><StartKeyframe>0,0.5:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="31"><ParameterID>2</ParameterID><Name>Position</Name>
                <CurrentValue>0.5:0.5</CurrentValue><StartKeyframe>0,0.5:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="32"><ParameterID>11</ParameterID><Name></Name>
                <CurrentValue>true</CurrentValue><StartKeyframe>0,true,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="33"><ParameterID>3</ParameterID><Name>Scale Height</Name>
                <CurrentValue>33.4</CurrentValue><StartKeyframe>0,33.4,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="34"><ParameterID>4</ParameterID><Name>Scale Width</Name>
                <CurrentValue>100</CurrentValue><StartKeyframe>0,100,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="35"><ParameterID>5</ParameterID><Name>Skew</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="36"><ParameterID>6</ParameterID><Name>Skew Axis</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="37"><ParameterID>7</ParameterID><Name>Rotation</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="38"><ParameterID>8</ParameterID><Name>Opacity</Name>
                <CurrentValue>100</CurrentValue><StartKeyframe>0,100,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="39"><ParameterID>9</ParameterID><Name></Name>
                <CurrentValue>false</CurrentValue><StartKeyframe>0,false,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="40"><ParameterID>10</ParameterID><Name>Shutter Angle</Name>
                <CurrentValue>360</CurrentValue><StartKeyframe>0,360,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="41"><ParameterID>12</ParameterID><Name>Sampling</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>

              <Param ObjectID="50"><ParameterID>1</ParameterID><Name>Reflection Center</Name>
                <CurrentValue>1:0.6657407283782959</CurrentValue><StartKeyframe>0,1:0.6657407283782959,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="51"><ParameterID>2</ParameterID><Name>Reflection Angle</Name>
                <CurrentValue>90</CurrentValue><StartKeyframe>0,90,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="52"><ParameterID>1</ParameterID><Name>Reflection Center</Name>
                <CurrentValue>0.3333333432674408:0.5</CurrentValue><StartKeyframe>0,0.3333333432674408:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="53"><ParameterID>2</ParameterID><Name>Reflection Angle</Name>
                <CurrentValue>180</CurrentValue><StartKeyframe>0,180,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="54"><ParameterID>1</ParameterID><Name>Reflection Center</Name>
                <CurrentValue>0.66614586114883423:0.5</CurrentValue><StartKeyframe>0,0.66614586114883423:0.5,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="55"><ParameterID>2</ParameterID><Name>Reflection Angle</Name>
                <CurrentValue>0</CurrentValue><StartKeyframe>0,0,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="56"><ParameterID>1</ParameterID><Name>Reflection Center</Name>
                <CurrentValue>1:0.3342592716217041</CurrentValue><StartKeyframe>0,1:0.3342592716217041,0,0,0,0.333,0,0.333</StartKeyframe></Param>
              <Param ObjectID="57"><ParameterID>2</ParameterID><Name>Reflection Angle</Name>
                <CurrentValue>-90</CurrentValue><StartKeyframe>0,-90,0,0,0,0.333,0,0.333</StartKeyframe></Param>
            </PremiereData>
        """.trimIndent()
    }
}
