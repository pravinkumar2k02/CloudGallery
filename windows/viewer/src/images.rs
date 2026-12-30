//! Decoding pictures for display.

use crate::error::{AppError, Res};
use eframe::egui::ColorImage;
use image::{DynamicImage, ImageDecoder, ImageReader, Limits, imageops::FilterType};
use std::io::Cursor;

/// Largest edge of a picture handed to the GPU. Bigger pictures are reduced (the original stays
/// intact and can be saved at full size).
pub const MAX_SIDE: u32 = 8192;

fn to_color_image(image: DynamicImage) -> ColorImage {
    let rgba = image.into_rgba8();
    let size = [rgba.width() as usize, rgba.height() as usize];
    ColorImage::from_rgba_unmultiplied(size, rgba.as_raw())
}

/// Longest side of a thumbnail made here, in pixels (the phone's own previews are about as big).
pub const THUMBNAIL_SIDE: u32 = 256;

/// Shrinks `image` to a thumbnail and encodes it as JPEG, to keep in the thumbnail cache.
pub fn thumbnail_jpeg(image: &ColorImage, side: u32) -> Res<Vec<u8>> {
    let [width, height] = image.resolution();
    if width == 0 || height == 0 {
        return Err(AppError::Image("the picture is empty".into()));
    }
    let mut rgb = Vec::with_capacity(width * height * 3);
    for pixel in image.pixels() {
        let [r, g, b, _] = pixel.to_array();
        rgb.extend_from_slice(&[r, g, b]);
    }
    let rgb = image::RgbImage::from_raw(width as u32, height as u32, rgb).ok_or_else(|| AppError::Image("bad picture size".into()))?;
    let mut picture = DynamicImage::ImageRgb8(rgb);
    if picture.width().max(picture.height()) > side {
        picture = picture.resize(side, side, FilterType::Triangle);
    }
    let rgb = picture.into_rgb8();
    let mut out = Vec::new();
    image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, 80)
        .encode_image(&rgb)
        .map_err(|e| AppError::Image(e.to_string()))?;
    Ok(out)
}

/// Sizes tried for the picture kept inside a backup, largest first.
const PREVIEW_SIDES: [u32; 6] = [256, 224, 192, 160, 128, 96];

/// A thumbnail small enough to be stored with the first part of a backup (as the phone does), or
/// `None` if no size gets the JPEG under the limit.
pub fn embedded_preview(image: &ColorImage) -> Option<ptg_core::catalog::EmbeddedPreview> {
    for side in PREVIEW_SIDES {
        let jpeg = thumbnail_jpeg(image, side).ok()?;
        if jpeg.len() > ptg_core::catalog::EmbeddedPreview::MAX_JPEG_BYTES {
            continue;
        }
        let [width, height] = decode_thumbnail(&jpeg).ok()?.resolution();
        return ptg_core::catalog::EmbeddedPreview::of(&jpeg, u32::try_from(width).ok()?, u32::try_from(height).ok()?);
    }
    None
}

/// Decodes a small JPEG thumbnail.
pub fn decode_thumbnail(jpeg: &[u8]) -> Res<ColorImage> {
    let image = image::load_from_memory_with_format(jpeg, image::ImageFormat::Jpeg)
        .map_err(|e| AppError::Image(e.to_string()))?;
    Ok(to_color_image(image))
}

/// Decodes a full picture, honouring its EXIF rotation and limiting memory use.
///
/// Returns the picture and its original size (before any reduction).
pub fn decode_full(bytes: &[u8], max_side: u32) -> Res<(ColorImage, [u32; 2])> {
    let reader = ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .map_err(|e| AppError::Image(e.to_string()))?;
    let mut decoder = reader.into_decoder().map_err(|e| AppError::Image(e.to_string()))?;
    let mut limits = Limits::default();
    limits.max_alloc = Some(1024 * 1024 * 1024);
    decoder.set_limits(limits).map_err(|e| AppError::Image(e.to_string()))?;
    let orientation = decoder.orientation().map_err(|e| AppError::Image(e.to_string()))?;
    let mut image = DynamicImage::from_decoder(decoder).map_err(|e| AppError::Image(e.to_string()))?;
    image.apply_orientation(orientation);
    let original = [image.width(), image.height()];
    if image.width().max(image.height()) > max_side {
        image = image.resize(max_side, max_side, FilterType::Triangle);
    }
    Ok((to_color_image(image), original))
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageEncoder, codecs::jpeg::JpegEncoder};

    fn jpeg(width: u32, height: u32) -> Vec<u8> {
        let pixels = vec![120u8; (width * height * 3) as usize];
        let mut out = Vec::new();
        JpegEncoder::new(&mut out).write_image(&pixels, width, height, image::ExtendedColorType::Rgb8).unwrap();
        out
    }

    #[test]
    fn a_thumbnail_is_small_upright_and_decodes_again() {
        // 600 x 300: left half red, right half blue.
        let mut pixels = Vec::new();
        for _y in 0..300 {
            for x in 0..600 {
                pixels.push(if x < 300 { eframe::egui::Color32::from_rgb(220, 20, 20) } else { eframe::egui::Color32::from_rgb(20, 20, 220) });
            }
        }
        let big = ColorImage::new([600, 300], pixels);
        let jpeg = thumbnail_jpeg(&big, THUMBNAIL_SIDE).unwrap();
        assert!(jpeg.len() < 8 * 1024, "a thumbnail is small ({} bytes)", jpeg.len());
        let back = decode_thumbnail(&jpeg).unwrap();
        assert_eq!(back.resolution(), [256, 128], "aspect ratio kept, longest side 256");
        let left = back.pixels()[64 * 256 + 20];
        let right = back.pixels()[64 * 256 + 235];
        assert!(left.r() > 150 && left.b() < 80, "left stays red: {left:?}");
        assert!(right.b() > 150 && right.r() < 80, "right stays blue: {right:?}");
        // A picture that is already small is not enlarged.
        let tiny = ColorImage::new([40, 20], vec![eframe::egui::Color32::GRAY; 800]);
        assert_eq!(decode_thumbnail(&thumbnail_jpeg(&tiny, THUMBNAIL_SIDE).unwrap()).unwrap().resolution(), [40, 20]);
        assert!(thumbnail_jpeg(&ColorImage::new([0, 0], vec![]), THUMBNAIL_SIDE).is_err());
    }

    #[test]
    fn a_backup_preview_fits_the_limit_even_for_a_noisy_picture() {
        // Random-looking pixels compress badly: the preview must still be made small enough.
        let mut state = 12345u32;
        let pixels: Vec<eframe::egui::Color32> = (0..800 * 600)
            .map(|_| {
                state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                eframe::egui::Color32::from_rgb((state >> 8) as u8, (state >> 16) as u8, (state >> 24) as u8)
            })
            .collect();
        let preview = embedded_preview(&ColorImage::new([800, 600], pixels)).expect("some size fits");
        let jpeg = preview.decode().expect("a valid JPEG within the limit");
        assert!(jpeg.len() <= ptg_core::catalog::EmbeddedPreview::MAX_JPEG_BYTES);
        let shown = decode_thumbnail(&jpeg).unwrap().resolution();
        assert_eq!([preview.width as usize, preview.height as usize], shown, "the stored size is the real size");
        assert!(shown[0] > shown[1], "aspect ratio kept");
        assert!(embedded_preview(&ColorImage::new([0, 0], vec![])).is_none());
    }

    #[test]
    fn decodes_and_limits_size() {
        let bytes = jpeg(400, 200);
        let (image, original) = decode_full(&bytes, 4096).unwrap();
        assert_eq!(original, [400, 200]);
        assert_eq!(image.resolution(), [400, 200]);
        let (small, original) = decode_full(&bytes, 100).unwrap();
        assert_eq!(original, [400, 200]);
        assert_eq!(small.resolution(), [100, 50]);
        assert_eq!(decode_thumbnail(&bytes).unwrap().resolution(), [400, 200]);
    }

    #[test]
    fn rejects_non_images() {
        assert!(decode_full(b"definitely not a picture, just text", 4096).is_err());
        assert!(decode_thumbnail(&[0xFF, 0xD8, 0xFF, 0x00]).is_err());
    }
}
