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
