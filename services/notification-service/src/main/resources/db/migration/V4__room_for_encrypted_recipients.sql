-- Recipients are stored encrypted (AES-256-GCM, base64, with IV, tag and key id): a 320-character
-- address takes up to about 460. Widening a VARCHAR changes only the catalog: no rewrite, no lock
-- beyond a moment.
ALTER TABLE notifications ALTER COLUMN recipient TYPE VARCHAR(600);
