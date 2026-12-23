-- Group access: the member's stable id in the directory (entryUUID, nsUniqueId or objectGUID, as
-- "attribute=value"), kept with a time-limited membership so that its end date follows the member
-- when their entry is renamed or moved outside the portal (P2-GRP-05). Null for a member value
-- that is not a DN, and until the hourly run has read it for a membership recorded earlier.
-- Additive: an older release neither reads nor writes the column.
ALTER TABLE dsp_group_membership_expiry ADD COLUMN member_id TEXT;
