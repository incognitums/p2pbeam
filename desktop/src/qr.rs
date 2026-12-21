use eframe::egui::ColorImage;
use qrcode::{Color, QrCode};

pub struct QrBuffer {
    pub width: usize,
    pub height: usize,
    pub rgba: Vec<u8>,
}

/// Render a pairing code string into an RGBA buffer with a crisp white quiet zone.
pub fn render_qr_buffer(data: &str, quiet_zone_modules: usize) -> Result<QrBuffer, String> {
    let code = QrCode::new(data.as_bytes()).map_err(|e| format!("QR encode error: {e}"))?;
    let modules = code.width();
    let total = modules + quiet_zone_modules * 2;
    let mut rgba = vec![255u8; total * total * 4];

    for y in 0..modules {
        for x in 0..modules {
            let color = code[(x, y)];
            if color == Color::Dark {
                let px = x + quiet_zone_modules;
                let py = y + quiet_zone_modules;
                let idx = (py * total + px) * 4;
                // Deep navy ink (#0B1220) on pure white quiet zone for high contrast
                rgba[idx] = 0x0B;
                rgba[idx + 1] = 0x12;
                rgba[idx + 2] = 0x20;
                rgba[idx + 3] = 0xFF;
            }
        }
    }

    Ok(QrBuffer {
        width: total,
        height: total,
        rgba,
    })
}

pub fn qr_to_color_image(data: &str) -> Result<ColorImage, String> {
    let buf = render_qr_buffer(data, 2)?;
    Ok(ColorImage::from_rgba_unmultiplied(
        [buf.width, buf.height],
        &buf.rgba,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_qr_buffer_for_sample_b2_pairing_code() {
        let sample = "B2.sample_payload_for_p2pbeam_desktop_unit_test_0123456789";
        let buf = render_qr_buffer(sample, 2).expect("should generate QR buffer");
        assert!(buf.width > 20);
        assert_eq!(buf.width, buf.height);
        assert_eq!(buf.rgba.len(), buf.width * buf.height * 4);
        // Top-left corner must be white quiet zone
        assert_eq!(&buf.rgba[0..4], &[255, 255, 255, 255]);
    }
}
