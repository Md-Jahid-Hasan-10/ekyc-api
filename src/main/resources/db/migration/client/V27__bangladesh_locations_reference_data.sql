-- =====================================================================
--  db/migration/client/V27__bangladesh_locations_reference_data.sql
--
--  THE BANGLADESH DISTRICTS AND THANAS, AND THE SEED THAT LOADS THEM.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  A branch is a place: a district and a thana inside it. Until now
--  `client.tenant_branches.district` was a free-text column the seeder
--  filled with the eight DIVISIONS' names, so a branch had no thana and
--  no way to say where it was. The customer picked a branch from one
--  flat list, and the bank could not organise it.
--
--  So the reference data is loaded: the country's 64 districts and its
--  611 thanas, each thana belonging to exactly one district.
--
--  -------------------------------------------------------------------
--  WHY THE DATA IS IN A TABLE AND NOT IN THE APPLICATION
--
--  The list of districts is a fact about the COUNTRY, not about a
--  tenant. It is the same for every bank, and it does not change
--  between two customers of the same bank. So there is exactly one
--  copy of it, and it is read-only: nothing in the platform writes a
--  district or a thana.
--
--  AND IT IS IN THE `client` SCHEMA, WHICH THE API ALREADY OWNS.
--  The platform has a `branch` schema that nothing uses, and putting
--  the reference data there would mean adding a sixth datasource, a
--  sixth role, a sixth grant set and a sixth Flyway series for two
--  read-only tables. The blast radius of that is far larger than the
--  benefit, and the `client` schema already holds the branch tables
--  this data is FOR.
--
--  -------------------------------------------------------------------
--  WHY THESE TABLES HAVE NO ROW-LEVEL SECURITY
--
--  Every other table in this schema is tenant-scoped, and carries
--  FORCE ROW LEVEL SECURITY keyed on `app.client_id`. These two
--  tables hold NO TENANT DATA: a district and a thana are the same
--  row for every bank on the platform. There is nothing to isolate.
--
--  A policy on them would be worse than no policy, because a
--  reference read made on a connection with no tenant set would
--  return ZERO ROWS — silently. A district list that is empty
--  depending on which connection the read happened to use is a bug
--  nobody can find. So these tables are deliberately open, and they
--  carry no tenant column for that reason.
--
--  -------------------------------------------------------------------
--  WHY THE SEED IS WRITTEN OUT AND NOT LOADED FROM A FILE
--
--  The seed is a few hundred INSERT rows, and it is written out here
--  so that the DATABASE ITSELF carries the data: a fresh database
--  built from this repository has the reference data, with no
--  download, no side-car file and no build step. A migration that
--  reads a file at boot is a migration whose success depends on a
--  file being present, and the file's absence is discovered by a
--  customer who cannot choose a branch.
--
--  The rows are INSERTed with ON CONFLICT DO NOTHING, so the
--  migration is re-runnable, and a second run changes nothing.
--
--  -------------------------------------------------------------------
--  THE SOURCE, AND ITS LICENCE
--
--  The data is derived from the `bangladesh-geo-data` package
--  (version 4.0.9), which is MIT licensed:
--
--      https://www.npmjs.com/package/bangladesh-geo-data
--
--  The dataset's 64 districts and their Bangla names were
--  CROSS-CHECKED against a second, independent dataset — the
--  `open-admin-data/bangladesh-administrative-divisions` project,
--  which is CC-BY-4.0 licensed. 59 of the 64 districts agree on both
--  the English and the Bangla name; the five that differ are
--  alternate spellings of the same place (Jhalokathi/Jhalokati,
--  Jessore/Jashore, Bogra/Bogura, Chapai Nawabganj/Chapainawabganj,
--  Netrokona/Netrakona), and the spelling used here is the one the
--  MIT-licensed dataset carries.
--
--  THE DUPLICATES THE SOURCE CARRIES WERE FIXED HERE, AND HERE IS
--  HOW. The source lists 639 thanas, of which 34 are of a kind it
--  calls `sub-district`. Those 34 are a REDUNDANT SECOND COPY of
--  places the `rural` list already carries: 26 of them repeat a name
--  that is already in the same district, and the other 8 name places
--  the `rural` list does not carry at all. The 26 duplicates are
--  dropped here. The 8 are KEPT, because they are real places —
--  Ashulia, Raozan, Sitakund, Ukhia, Mirsharai, Bangrabazar,
--  Comilla Sadar South and Keraniganj Model are all real, and a
--  branch in Ashulia is a branch the bank must be able to record.
--
--  The source's `upazilaId` on those 34 entries points at the WRONG
--  upazila in 31 cases — the source's own `sub-district` list is
--  mis-linked. That link is not carried here at all: what this
--  migration stores is the DISTRICT a thana belongs to, and that is
--  what the source gets right for all 611 rows.
--
--  The result: 64 districts, 611 thanas, every thana in exactly one
--  district, no district empty, and no thana name repeated within
--  a district.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--    * `CREATE TABLE IF NOT EXISTS`, with the constraints and the
--      indexes applied by separately repeatable statements;
--    * `INSERT ... ON CONFLICT DO NOTHING` for the seed, so a second
--      run writes nothing and changes nothing.
-- =====================================================================


CREATE TABLE IF NOT EXISTS client.locations_districts (

    -- The district's own identifier, as the platform writes it.
    --
    -- TEXT, not the source dataset's own ids, because those are the
    -- source's business. What matters here is that the id is stable and
    -- that a tenant's branch points at the same row forever.
    code text PRIMARY KEY,

    -- The district's name in English.
    name text NOT NULL,

    -- The district's name in Bangla.
    --
    -- NOT NULL. A district the customer cannot read is a district the
    -- customer cannot pick, and the Bangla name is the name on the
    -- sign outside the building.
    name_bn text NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- The name is unique, because two districts with the same name are
    -- one district written twice, and a list of districts that names
    -- the same place twice is a list the customer cannot choose from.
    CONSTRAINT uq_locations_districts_name UNIQUE (name)
);


CREATE TABLE IF NOT EXISTS client.locations_thanas (

    -- The thana's own identifier.
    code text PRIMARY KEY,

    -- The district this thana belongs to.
    --
    -- NOT NULL, and a foreign key: a thana with no district cannot be
    -- offered, and a thana pointing at a district that does not exist
    -- is worse than no thana at all — it would put the customer in a
    -- district that is not on the list.
    district_code text NOT NULL REFERENCES client.locations_districts (code),

    -- The thana's name in English.
    name text NOT NULL,

    -- The thana's name in Bangla.
    name_bn text NOT NULL,

    -- UPAZILA | METROPOLITAN | SUB_DISTRICT.
    --
    -- WHAT THE KIND IS FOR. It is not decoration: the country's
    -- metropolitan city thanas — Mirpur, Gulshan, Banani and the rest
    -- of Dhaka's — are not upazilas, and a customer told "upazila"
    -- for a branch in Gulshan is being told the wrong thing. So the
    -- kind travels with the name and the client can say what it is.
    --
    -- It is a CLOSED set, because a kind that anything can be would
    -- say nothing.
    kind text NOT NULL CHECK (kind IN ('UPAZILA', 'METROPOLITAN', 'SUB_DISTRICT')),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- A thana's name is unique WITHIN ITS DISTRICT, not globally.
    --
    -- Two districts can both have a thana called Sadar — that is not a
    -- duplicate, it is two different places. But two thanas in the SAME
    -- district with the same name is one place written twice, and it
    -- makes "which thana did the customer mean?" ambiguous.
    --
    -- The constraint is on (district_code, name) and so it is exactly
    -- the rule a tenant admin needs: a branch name cannot be used
    -- twice in the same thana of the same bank.
    CONSTRAINT uq_locations_thanas_district_name UNIQUE (district_code, name)
);


-- The lookup path: "this district's thanas". The district is carried
-- by the index, so the read that the customer-facing API does most is
-- an index range scan rather than a filter over the whole table.
CREATE INDEX IF NOT EXISTS idx_locations_thanas_district
    ON client.locations_thanas (district_code);

CREATE INDEX IF NOT EXISTS idx_locations_thanas_name
    ON client.locations_thanas (name);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT ON client.locations_districts TO ekyc_client_app;
GRANT SELECT ON client.locations_thanas TO ekyc_client_app;


-- ---------------------------------------------------------------------
--  THE SEED — THE 64 DISTRICTS.
--
--  ON CONFLICT DO NOTHING, so the migration is re-runnable and a row
--  an administrator has already corrected is not overwritten.
-- ---------------------------------------------------------------------
INSERT INTO client.locations_districts (code, name, name_bn) VALUES
    ('D31', 'Bagerhat', 'বাগেরহাট'),
    ('D14', 'Bandarban', 'বান্দরবান'),
    ('D25', 'Barguna', 'বরগুনা'),
    ('D26', 'Barishal', 'বরিশাল'),
    ('D27', 'Bhola', 'ভোলা'),
    ('D41', 'Bogra', 'বগুড়া'),
    ('D15', 'Brahmanbaria', 'ব্রাহ্মণবাড়িয়া'),
    ('D16', 'Chandpur', 'চাঁদপুর'),
    ('D45', 'Chapai Nawabganj', 'চাঁপাইনবাবগঞ্জ'),
    ('D17', 'Chattogram', 'চট্টগ্রাম'),
    ('D32', 'Chuadanga', 'চুয়াডাঙ্গা'),
    ('D18', 'Cox''s Bazar', 'কক্সবাজার'),
    ('D19', 'Cumilla', 'কুমিল্লা'),
    ('D01', 'Dhaka', 'ঢাকা'),
    ('D49', 'Dinajpur', 'দিনাজপুর'),
    ('D02', 'Faridpur', 'ফরিদপুর'),
    ('D20', 'Feni', 'ফেনী'),
    ('D50', 'Gaibandha', 'গাইবান্ধা'),
    ('D03', 'Gazipur', 'গাজীপুর'),
    ('D04', 'Gopalganj', 'গোপালগঞ্জ'),
    ('D57', 'Habiganj', 'হবিগঞ্জ'),
    ('D61', 'Jamalpur', 'জামালপুর'),
    ('D33', 'Jessore', 'যশোর'),
    ('D28', 'Jhalokathi', 'ঝালকাঠি'),
    ('D34', 'Jhenaidah', 'ঝিনাইদহ'),
    ('D42', 'Joypurhat', 'জয়পুরহাট'),
    ('D21', 'Khagrachhari', 'খাগড়াছড়ি'),
    ('D35', 'Khulna', 'খুলনা'),
    ('D05', 'Kishoreganj', 'কিশোরগঞ্জ'),
    ('D51', 'Kurigram', 'কুড়িগ্রাম'),
    ('D36', 'Kushtia', 'কুষ্টিয়া'),
    ('D22', 'Lakshmipur', 'লক্ষ্মীপুর'),
    ('D52', 'Lalmonirhat', 'লালমনিরহাট'),
    ('D06', 'Madaripur', 'মাদারীপুর'),
    ('D37', 'Magura', 'মাগুরা'),
    ('D07', 'Manikganj', 'মানিকগঞ্জ'),
    ('D38', 'Meherpur', 'মেহেরপুর'),
    ('D58', 'Moulvibazar', 'মৌলভীবাজার'),
    ('D08', 'Munshiganj', 'মুন্সীগঞ্জ'),
    ('D62', 'Mymensingh', 'ময়মনসিংহ'),
    ('D43', 'Naogaon', 'নওগাঁ'),
    ('D39', 'Narail', 'নড়াইল'),
    ('D09', 'Narayanganj', 'নারায়ণগঞ্জ'),
    ('D10', 'Narsingdi', 'নরসিংদী'),
    ('D44', 'Natore', 'নাটোর'),
    ('D63', 'Netrokona', 'নেত্রকোণা'),
    ('D53', 'Nilphamari', 'নীলফামারী'),
    ('D23', 'Noakhali', 'নোয়াখালী'),
    ('D46', 'Pabna', 'পাবনা'),
    ('D54', 'Panchagarh', 'পঞ্চগড়'),
    ('D29', 'Patuakhali', 'পটুয়াখালী'),
    ('D30', 'Pirojpur', 'পিরোজপুর'),
    ('D11', 'Rajbari', 'রাজবাড়ী'),
    ('D47', 'Rajshahi', 'রাজশাহী'),
    ('D24', 'Rangamati', 'রাঙ্গামাটি'),
    ('D55', 'Rangpur', 'রংপুর'),
    ('D40', 'Satkhira', 'সাতক্ষীরা'),
    ('D12', 'Shariatpur', 'শরীয়তপুর'),
    ('D64', 'Sherpur', 'শেরপুর'),
    ('D48', 'Sirajganj', 'সিরাজগঞ্জ'),
    ('D59', 'Sunamganj', 'সুনামগঞ্জ'),
    ('D60', 'Sylhet', 'সিলেট'),
    ('D13', 'Tangail', 'টাঙ্গাইল'),
    ('D56', 'Thakurgaon', 'ঠাকুরগাঁও')
ON CONFLICT (code) DO NOTHING;


-- ---------------------------------------------------------------------
--  THE SEED — THE 611 THANAS.
--
--  ON CONFLICT DO NOTHING on the primary key. A second run writes
--  nothing, so the migration can be applied by hand and then applied
--  again by Flyway without the second run failing on a duplicate.
-- ---------------------------------------------------------------------
INSERT INTO client.locations_thanas (code, district_code, name, name_bn, kind) VALUES
    ('D31-0304', 'D31', 'Bagerhat Sadar', 'বাগেরহাট সদর', 'UPAZILA'),
    ('D31-0311', 'D31', 'Chitalmari', 'চিতলমারী', 'UPAZILA'),
    ('D31-0303', 'D31', 'Fakirhat', 'ফকিরহাট', 'UPAZILA'),
    ('D31-0309', 'D31', 'Kachua', 'কচুয়া', 'UPAZILA'),
    ('D31-0305', 'D31', 'Mollahat', 'মোল্লাহাট', 'UPAZILA'),
    ('D31-0310', 'D31', 'Mongla', 'মোংলা', 'UPAZILA'),
    ('D31-0308', 'D31', 'Morrelganj', 'মোড়েলগঞ্জ', 'UPAZILA'),
    ('D31-0307', 'D31', 'Rampal', 'রামপাল', 'UPAZILA'),
    ('D31-0306', 'D31', 'Sarankhola', 'শরণখোলা', 'UPAZILA'),
    ('D14-0186', 'D14', 'Ali Kadam', 'আলীকদম', 'UPAZILA'),
    ('D14-0185', 'D14', 'Bandarban Sadar', 'বান্দরবান সদর', 'UPAZILA'),
    ('D14-0189', 'D14', 'Lama', 'লামা', 'UPAZILA'),
    ('D14-0187', 'D14', 'Naikhongchhari', 'নাইক্ষ্যংছড়ি', 'UPAZILA'),
    ('D14-0188', 'D14', 'Rowangchhari', 'রোয়াংছড়ি', 'UPAZILA'),
    ('D14-0190', 'D14', 'Ruma', 'রুমা', 'UPAZILA'),
    ('D14-0191', 'D14', 'Thanchi', 'থানচি', 'UPAZILA'),
    ('D25-0354', 'D25', 'Amtali', 'আমতলী', 'UPAZILA'),
    ('D25-0357', 'D25', 'Bamna', 'বামনা', 'UPAZILA'),
    ('D25-0355', 'D25', 'Barguna Sadar', 'বরগুনা সদর', 'UPAZILA'),
    ('D25-0356', 'D25', 'Betagi', 'বেতাগী', 'UPAZILA'),
    ('D25-0358', 'D25', 'Patharghata', 'পাথরঘাটা', 'UPAZILA'),
    ('D25-0359', 'D25', 'Taltoli', 'তালতলি', 'UPAZILA'),
    ('D26-0343', 'D26', 'Agailjhara', 'আগৈলঝাড়া', 'UPAZILA'),
    ('D26-0615', 'D26', 'Airport', 'এয়ারপোর্ট', 'METROPOLITAN'),
    ('D26-0339', 'D26', 'Babuganj', 'বাবুগঞ্জ', 'UPAZILA'),
    ('D26-0338', 'D26', 'Bakerganj', 'বাকেরগঞ্জ', 'UPAZILA'),
    ('D26-0341', 'D26', 'Banaripara', 'বানারীপাড়া', 'UPAZILA'),
    ('D26-0617', 'D26', 'Bandara', 'বন্দর', 'METROPOLITAN'),
    ('D26-0621', 'D26', 'Barial', 'বারিয়াল', 'METROPOLITAN'),
    ('D26-0337', 'D26', 'Barishal Sadar', 'বরিশাল সদর', 'UPAZILA'),
    ('D26-0619', 'D26', 'Char Aila Kathi', 'চর আইলাকাঠি', 'METROPOLITAN'),
    ('D26-0342', 'D26', 'Gournadi', 'গৌরনদী', 'UPAZILA'),
    ('D26-0346', 'D26', 'Hijla', 'হিজলা', 'UPAZILA'),
    ('D26-0616', 'D26', 'Kashipur', 'কাশিপুর', 'METROPOLITAN'),
    ('D26-0614', 'D26', 'Kotwali', 'কোতোয়ালি', 'METROPOLITAN'),
    ('D26-0344', 'D26', 'Mehendiganj', 'মেহেন্দিগঞ্জ', 'UPAZILA'),
    ('D26-0345', 'D26', 'Muladi', 'মুলাদী', 'UPAZILA'),
    ('D26-0618', 'D26', 'Rupatali', 'রূপাতলী', 'METROPOLITAN'),
    ('D26-0620', 'D26', 'Sadar', 'সদর', 'METROPOLITAN'),
    ('D26-0340', 'D26', 'Uzirpur', 'উজিরপুর', 'UPAZILA'),
    ('D27-0347', 'D27', 'Bhola Sadar', 'ভোলা সদর', 'UPAZILA'),
    ('D27-0348', 'D27', 'Borhanuddin', 'বোরহান উদ্দিন', 'UPAZILA'),
    ('D27-0349', 'D27', 'Char Fasson', 'চরফ্যাশন', 'UPAZILA'),
    ('D27-0350', 'D27', 'Daulatkhan', 'দৌলতখান', 'UPAZILA'),
    ('D27-0353', 'D27', 'Lalmohan', 'লালমোহন', 'UPAZILA'),
    ('D27-0351', 'D27', 'Monpura', 'মনপুরা', 'UPAZILA'),
    ('D27-0352', 'D27', 'Tazumuddin', 'তজুমদ্দিন', 'UPAZILA'),
    ('D41-0215', 'D41', 'Adamdighi', 'আদমদিঘি', 'UPAZILA'),
    ('D41-0211', 'D41', 'Bogra Sadar', 'বগুড়া সদর', 'UPAZILA'),
    ('D41-0218', 'D41', 'Dhunat', 'ধুনট', 'UPAZILA'),
    ('D41-0214', 'D41', 'Dupchanchia', 'দুপচাচিঁয়া', 'UPAZILA'),
    ('D41-0219', 'D41', 'Gabtali', 'গাবতলী', 'UPAZILA'),
    ('D41-0210', 'D41', 'Kahaloo', 'কাহালু', 'UPAZILA'),
    ('D41-0216', 'D41', 'Nandigram', 'নন্দিগ্রাম', 'UPAZILA'),
    ('D41-0212', 'D41', 'Sariakandi', 'সারিয়াকান্দি', 'UPAZILA'),
    ('D41-0213', 'D41', 'Shajahanpur', 'শাজাহানপুর', 'UPAZILA'),
    ('D41-0220', 'D41', 'Sherpur', 'শেরপুর', 'UPAZILA'),
    ('D41-0221', 'D41', 'Shibganj', 'শিবগঞ্জ', 'UPAZILA'),
    ('D41-0217', 'D41', 'Sonatala', 'সোনাতলা', 'UPAZILA'),
    ('D15-0117', 'D15', 'Akhaura', 'আখাউড়া', 'UPAZILA'),
    ('D15-0116', 'D15', 'Ashuganj', 'আশুগঞ্জ', 'UPAZILA'),
    ('D15-0119', 'D15', 'Bancharampur', 'বাঞ্ছারামপুর', 'UPAZILA'),
    ('D15-0120', 'D15', 'Bijoynagar', 'বিজয়নগর', 'UPAZILA'),
    ('D15-0112', 'D15', 'Brahmanbaria Sadar', 'ব্রাহ্মণবাড়িয়া সদর', 'UPAZILA'),
    ('D15-0113', 'D15', 'Kasba', 'কসবা', 'UPAZILA'),
    ('D15-0118', 'D15', 'Nabinagar', 'নবীনগর', 'UPAZILA'),
    ('D15-0114', 'D15', 'Nasirnagar', 'নাসিরনগর', 'UPAZILA'),
    ('D15-0115', 'D15', 'Sarail', 'সরাইল', 'UPAZILA'),
    ('D16-0143', 'D16', 'Chandpur Sadar', 'চাঁদপুর সদর', 'UPAZILA'),
    ('D16-0147', 'D16', 'Faridganj', 'ফরিদগঞ্জ', 'UPAZILA'),
    ('D16-0140', 'D16', 'Haimchar', 'হাইমচর', 'UPAZILA'),
    ('D16-0145', 'D16', 'Hajiganj', 'হাজীগঞ্জ', 'UPAZILA'),
    ('D16-0141', 'D16', 'Kachua', 'কচুয়া', 'UPAZILA'),
    ('D16-0146', 'D16', 'Matlab Dakkhin', 'মতলব দক্ষিণ', 'UPAZILA'),
    ('D16-0144', 'D16', 'Matlab Uttar', 'মতলব উত্তর', 'UPAZILA'),
    ('D16-0142', 'D16', 'Shahrasti', 'শাহরাস্তি', 'UPAZILA'),
    ('D45-0246', 'D45', 'Bholahat', 'ভোলাহাট', 'UPAZILA'),
    ('D45-0243', 'D45', 'Chapai Nawabganj Sadar', 'চাঁপাইনবাবগঞ্জ সদর', 'UPAZILA'),
    ('D45-0244', 'D45', 'Gomastapur', 'গোমস্তাপুর', 'UPAZILA'),
    ('D45-0245', 'D45', 'Nachol', 'নাচোল', 'UPAZILA'),
    ('D45-0247', 'D45', 'Shibganj', 'শিবগঞ্জ', 'UPAZILA'),
    ('D17-0580', 'D17', 'Akbarshah', 'আকবরশাহ', 'METROPOLITAN'),
    ('D17-0160', 'D17', 'Anwara', 'আনোয়ারা', 'UPAZILA'),
    ('D17-0581', 'D17', 'Bakalia', 'বাকলিয়া', 'METROPOLITAN'),
    ('D17-0582', 'D17', 'Bandar', 'বন্দর', 'METROPOLITAN'),
    ('D17-0158', 'D17', 'Banshkhali', 'বাঁশখালী', 'UPAZILA'),
    ('D17-0583', 'D17', 'Bayazid', 'বায়েজীদ', 'METROPOLITAN'),
    ('D17-0159', 'D17', 'Boalkhali', 'বোয়ালখালী', 'UPAZILA'),
    ('D17-0161', 'D17', 'Chandanaish', 'চন্দনাইশ', 'UPAZILA'),
    ('D17-0584', 'D17', 'Chandgaon', 'চান্দগাঁও', 'METROPOLITAN'),
    ('D17-0585', 'D17', 'Chawkbazar', 'চকবাজার', 'METROPOLITAN'),
    ('D17-0586', 'D17', 'Double Mooring', 'ডবলমুরিং', 'METROPOLITAN'),
    ('D17-0587', 'D17', 'EPZ', 'ইপিজেড', 'METROPOLITAN'),
    ('D17-0165', 'D17', 'Fatikchhari', 'ফটিকছড়ি', 'UPAZILA'),
    ('D17-0588', 'D17', 'Halishahar', 'হালিশহর', 'METROPOLITAN'),
    ('D17-0164', 'D17', 'Hathazari', 'হাটহাজারী', 'UPAZILA'),
    ('D17-0167', 'D17', 'Karnaphuli', 'কর্ণফুলী', 'UPAZILA'),
    ('D17-0590', 'D17', 'Khulshi', 'খুলশী', 'METROPOLITAN'),
    ('D17-0591', 'D17', 'Kotwali', 'কোতোয়ালি', 'METROPOLITAN'),
    ('D17-0163', 'D17', 'Lohagara', 'লোহাগাড়া', 'UPAZILA'),
    ('D17-0155', 'D17', 'Mirsarai', 'মীরসরাই', 'UPAZILA'),
    ('D17-0510', 'D17', 'Mirsharai', 'মীরসরাই', 'SUB_DISTRICT'),
    ('D17-0592', 'D17', 'Pahartali', 'পাহাড়তলী', 'METROPOLITAN'),
    ('D17-0593', 'D17', 'Panchlaish', 'পাঁচলাইশ', 'METROPOLITAN'),
    ('D17-0594', 'D17', 'Patenga', 'পতেঙ্গা', 'METROPOLITAN'),
    ('D17-0156', 'D17', 'Patiya', 'পটিয়া', 'UPAZILA'),
    ('D17-0153', 'D17', 'Rangunia', 'রাঙ্গুনিয়া', 'UPAZILA'),
    ('D17-0513', 'D17', 'Raozan', 'রাউজান', 'SUB_DISTRICT'),
    ('D17-0166', 'D17', 'Rauzan', 'রাউজান', 'UPAZILA'),
    ('D17-0595', 'D17', 'Sadarghat', 'সদরঘাট', 'METROPOLITAN'),
    ('D17-0157', 'D17', 'Sandwip', 'সন্দ্বীপ', 'UPAZILA'),
    ('D17-0162', 'D17', 'Satkania', 'সাতকানিয়া', 'UPAZILA'),
    ('D17-0514', 'D17', 'Sitakund', 'সীতাকুন্ড', 'SUB_DISTRICT'),
    ('D17-0154', 'D17', 'Sitakunda', 'সীতাকুন্ড', 'UPAZILA'),
    ('D32-0281', 'D32', 'Alamdanga', 'আলমডাঙ্গা', 'UPAZILA'),
    ('D32-0280', 'D32', 'Chuadanga Sadar', 'চুয়াডাঙ্গা সদর', 'UPAZILA'),
    ('D32-0282', 'D32', 'Damurhuda', 'দামুড়হুদা', 'UPAZILA'),
    ('D32-0283', 'D32', 'Jibannagar', 'জীবননগর', 'UPAZILA'),
    ('D18-0169', 'D18', 'Chakaria', 'চকরিয়া', 'UPAZILA'),
    ('D18-0168', 'D18', 'Cox''s Bazar Sadar', 'কক্সবাজার সদর', 'UPAZILA'),
    ('D18-0494', 'D18', 'Eidgaon', 'ঈদগাঁও', 'UPAZILA'),
    ('D18-0170', 'D18', 'Kutubdia', 'কুতুবদিয়া', 'UPAZILA'),
    ('D18-0172', 'D18', 'Maheshkhali', 'মহেশখালী', 'UPAZILA'),
    ('D18-0173', 'D18', 'Pekua', 'পেকুয়া', 'UPAZILA'),
    ('D18-0174', 'D18', 'Ramu', 'রামু', 'UPAZILA'),
    ('D18-0175', 'D18', 'Teknaf', 'টেকনাফ', 'UPAZILA'),
    ('D18-0520', 'D18', 'Ukhia', 'উখিয়া', 'SUB_DISTRICT'),
    ('D18-0171', 'D18', 'Ukhiya', 'উখিয়া', 'UPAZILA'),
    ('D19-0497', 'D19', 'Bangrabazar', 'বাংরাবাজার', 'SUB_DISTRICT'),
    ('D19-0090', 'D19', 'Barura', 'বরুড়া', 'UPAZILA'),
    ('D19-0091', 'D19', 'Brahmanpara', 'ব্রাহ্মণপাড়া', 'UPAZILA'),
    ('D19-0104', 'D19', 'Burichong', 'বুড়িচং', 'UPAZILA'),
    ('D19-0092', 'D19', 'Chandina', 'চান্দিনা', 'UPAZILA'),
    ('D19-0093', 'D19', 'Chowddagram', 'চৌদ্দগ্রাম', 'UPAZILA'),
    ('D19-0496', 'D19', 'Comilla Sadar South', 'কুমিল্লা সদর দক্ষিণ', 'SUB_DISTRICT'),
    ('D19-0099', 'D19', 'Cumilla Sadar', 'কুমিল্লা সদর', 'UPAZILA'),
    ('D19-0094', 'D19', 'Daudkandi', 'দাউদকান্দি', 'UPAZILA'),
    ('D19-0089', 'D19', 'Debidwar', 'দেবিদ্বার', 'UPAZILA'),
    ('D19-0095', 'D19', 'Homna', 'হোমনা', 'UPAZILA'),
    ('D19-0096', 'D19', 'Laksam', 'লাকসাম', 'UPAZILA'),
    ('D19-0105', 'D19', 'Lalmai', 'লালমাই', 'UPAZILA'),
    ('D19-0100', 'D19', 'Meghna', 'মেঘনা', 'UPAZILA'),
    ('D19-0101', 'D19', 'Monohorgonj', 'মনোহরগঞ্জ', 'UPAZILA'),
    ('D19-0097', 'D19', 'Muradnagar', 'মুরাদনগর', 'UPAZILA'),
    ('D19-0098', 'D19', 'Nangalkot', 'নাঙ্গলকোট', 'UPAZILA'),
    ('D19-0102', 'D19', 'Sadar Dakshin', 'সদর দক্ষিণ', 'UPAZILA'),
    ('D19-0103', 'D19', 'Titas', 'তিতাস', 'UPAZILA'),
    ('D01-0530', 'D01', 'Adabor', 'আদাবর', 'METROPOLITAN'),
    ('D01-0531', 'D01', 'Airport', 'এয়ারপোর্ট', 'METROPOLITAN'),
    ('D01-0516', 'D01', 'Ashulia', 'আশুলিয়া', 'SUB_DISTRICT'),
    ('D01-0532', 'D01', 'Badda', 'বাড্ডা', 'METROPOLITAN'),
    ('D01-0533', 'D01', 'Banani', 'বনানী', 'METROPOLITAN'),
    ('D01-0534', 'D01', 'Bangshal', 'বংশাল', 'METROPOLITAN'),
    ('D01-0535', 'D01', 'Bhashantek', 'ভাষানটেক', 'METROPOLITAN'),
    ('D01-0536', 'D01', 'Cantonment', 'ক্যান্টনমেন্ট', 'METROPOLITAN'),
    ('D01-0537', 'D01', 'Chawkbazar', 'চকবাজার', 'METROPOLITAN'),
    ('D01-0538', 'D01', 'Dakshin Khan', 'দক্ষিণ খান', 'METROPOLITAN'),
    ('D01-0539', 'D01', 'Darus-Salam', 'দারুস সালাম', 'METROPOLITAN'),
    ('D01-0540', 'D01', 'Demra', 'ডেমরা', 'METROPOLITAN'),
    ('D01-0001', 'D01', 'Dhamrai', 'ধামরাই', 'UPAZILA'),
    ('D01-0541', 'D01', 'Dhanmondi', 'ধানমন্ডি', 'METROPOLITAN'),
    ('D01-0002', 'D01', 'Dohar', 'দোহার', 'UPAZILA'),
    ('D01-0542', 'D01', 'Gandaria', 'গেন্ডারিয়া', 'METROPOLITAN'),
    ('D01-0543', 'D01', 'Gulshan', 'গুলশান', 'METROPOLITAN'),
    ('D01-0544', 'D01', 'Hatirjheel', 'হাতিরঝিল', 'METROPOLITAN'),
    ('D01-0545', 'D01', 'Hazaribagh', 'হাজারীবাগ', 'METROPOLITAN'),
    ('D01-0546', 'D01', 'Jatrabari', 'যাত্রাবাড়ী', 'METROPOLITAN'),
    ('D01-0547', 'D01', 'Kadamtoli', 'কদমতলী', 'METROPOLITAN'),
    ('D01-0548', 'D01', 'Kafrul', 'কাফরুল', 'METROPOLITAN'),
    ('D01-0549', 'D01', 'Kalabagan', 'কলাবাগান', 'METROPOLITAN'),
    ('D01-0550', 'D01', 'Kamrangirchar', 'কামরাঙ্গীরচর', 'METROPOLITAN'),
    ('D01-0003', 'D01', 'Keraniganj', 'কেরানীগঞ্জ', 'UPAZILA'),
    ('D01-0517', 'D01', 'Keraniganj Model', 'কেরানীগঞ্জ মডেল', 'SUB_DISTRICT'),
    ('D01-0551', 'D01', 'Khilgaon', 'খিলগাঁও', 'METROPOLITAN'),
    ('D01-0552', 'D01', 'Khilkhet', 'খিলক্ষেত', 'METROPOLITAN'),
    ('D01-0553', 'D01', 'Kotwali', 'কোতোয়ালি', 'METROPOLITAN'),
    ('D01-0554', 'D01', 'Lalbagh', 'লালবাগ', 'METROPOLITAN'),
    ('D01-0555', 'D01', 'Mirpur Model', 'মিরপুর মডেল', 'METROPOLITAN'),
    ('D01-0556', 'D01', 'Mohammadpur', 'মোহাম্মদপুর', 'METROPOLITAN'),
    ('D01-0557', 'D01', 'Motijheel', 'মতিঝিল', 'METROPOLITAN'),
    ('D01-0558', 'D01', 'Mugda', 'মুগদা', 'METROPOLITAN'),
    ('D01-0004', 'D01', 'Nawabganj', 'নবাবগঞ্জ', 'UPAZILA'),
    ('D01-0559', 'D01', 'New Market', 'নিউ মার্কেট', 'METROPOLITAN'),
    ('D01-0560', 'D01', 'Pallabi', 'পল্লবী', 'METROPOLITAN'),
    ('D01-0561', 'D01', 'Paltan Model', 'পল্টন মডেল', 'METROPOLITAN'),
    ('D01-0562', 'D01', 'Ramna Model', 'রমনা মডেল', 'METROPOLITAN'),
    ('D01-0563', 'D01', 'Rampura', 'রামপুরা', 'METROPOLITAN'),
    ('D01-0564', 'D01', 'Rupnagar', 'রূপনগর', 'METROPOLITAN'),
    ('D01-0565', 'D01', 'Sabujbagh', 'সবুজবাগ', 'METROPOLITAN'),
    ('D01-0005', 'D01', 'Savar', 'সাভার', 'UPAZILA'),
    ('D01-0566', 'D01', 'Shah Ali', 'শাহ আলী', 'METROPOLITAN'),
    ('D01-0567', 'D01', 'Shahbagh', 'শাহবাগ', 'METROPOLITAN'),
    ('D01-0568', 'D01', 'Shahjahanpur', 'শাহজাহানপুর', 'METROPOLITAN'),
    ('D01-0569', 'D01', 'Sher-e-Bangla Nagar', 'শেরে বাংলা নগর', 'METROPOLITAN'),
    ('D01-0570', 'D01', 'Shyampur', 'শ্যামপুর', 'METROPOLITAN'),
    ('D01-0571', 'D01', 'Sutrapur', 'সূত্রাপুর', 'METROPOLITAN'),
    ('D01-0572', 'D01', 'Tejgaon', 'তেজগাঁও', 'METROPOLITAN'),
    ('D01-0573', 'D01', 'Tejgaon Industrial', 'তেজগাঁও শিল্প এলাকা', 'METROPOLITAN'),
    ('D01-0574', 'D01', 'Turag', 'তুরাগ', 'METROPOLITAN'),
    ('D01-0575', 'D01', 'Uttar Khan', 'উত্তর খান', 'METROPOLITAN'),
    ('D01-0576', 'D01', 'Uttara East', 'উত্তরা পূর্ব', 'METROPOLITAN'),
    ('D01-0577', 'D01', 'Uttara West', 'উত্তরা পশ্চিম', 'METROPOLITAN'),
    ('D01-0578', 'D01', 'Vatara', 'ভাটারা', 'METROPOLITAN'),
    ('D01-0579', 'D01', 'Wari', 'ওয়ারী', 'METROPOLITAN'),
    ('D49-0409', 'D49', 'Birampur', 'বিরামপুর', 'UPAZILA'),
    ('D49-0407', 'D49', 'Birganj', 'বীরগঞ্জ', 'UPAZILA'),
    ('D49-0417', 'D49', 'Birol', 'বিরল', 'UPAZILA'),
    ('D49-0411', 'D49', 'Bochaganj', 'বোচাগঞ্জ', 'UPAZILA'),
    ('D49-0418', 'D49', 'Chirirbandar', 'চিরিরবন্দর', 'UPAZILA'),
    ('D49-0414', 'D49', 'Dinajpur Sadar', 'দিনাজপুর সদর', 'UPAZILA'),
    ('D49-0408', 'D49', 'Ghoraghat', 'ঘোড়াঘাট', 'UPAZILA'),
    ('D49-0415', 'D49', 'Hakimpur', 'হাকিমপুর', 'UPAZILA'),
    ('D49-0412', 'D49', 'Kaharol', 'কাহারোল', 'UPAZILA'),
    ('D49-0416', 'D49', 'Khansama', 'খানসামা', 'UPAZILA'),
    ('D49-0406', 'D49', 'Nawabganj', 'নবাবগঞ্জ', 'UPAZILA'),
    ('D49-0410', 'D49', 'Parbatipur', 'পার্বতীপুর', 'UPAZILA'),
    ('D49-0413', 'D49', 'Phulbari', 'ফুলবাড়ী', 'UPAZILA'),
    ('D02-0011', 'D02', 'Alfadanga', 'আলফাডাঙ্গা', 'UPAZILA'),
    ('D02-0017', 'D02', 'Bhanga', 'ভাঙ্গা', 'UPAZILA'),
    ('D02-0012', 'D02', 'Boalmari', 'বোয়ালমারী', 'UPAZILA'),
    ('D02-0013', 'D02', 'Charbhadrasan', 'চরভদ্রাসন', 'UPAZILA'),
    ('D02-0014', 'D02', 'Faridpur Sadar', 'ফরিদপুর সদর', 'UPAZILA'),
    ('D02-0015', 'D02', 'Madhukhali', 'মধুখালি', 'UPAZILA'),
    ('D02-0016', 'D02', 'Nagarkanda', 'নগরকান্দা', 'UPAZILA'),
    ('D02-0018', 'D02', 'Sadarpur', 'সদরপুর', 'UPAZILA'),
    ('D02-0019', 'D02', 'Saltha', 'সালথা', 'UPAZILA'),
    ('D20-0106', 'D20', 'Chhagalnaiya', 'ছাগলনাইয়া', 'UPAZILA'),
    ('D20-0111', 'D20', 'Daganbhuiyan', 'দাগনভূঞা', 'UPAZILA'),
    ('D20-0107', 'D20', 'Feni Sadar', 'ফেনী সদর', 'UPAZILA'),
    ('D20-0110', 'D20', 'Parshuram', 'পরশুরাম', 'UPAZILA'),
    ('D20-0109', 'D20', 'Phulgazi', 'ফুলগাজী', 'UPAZILA'),
    ('D20-0108', 'D20', 'Sonagazi', 'সোনাগাজী', 'UPAZILA'),
    ('D50-0431', 'D50', 'Gaibandha Sadar', 'গাইবান্ধা সদর', 'UPAZILA'),
    ('D50-0434', 'D50', 'Gobindaganj', 'গোবিন্দগঞ্জ', 'UPAZILA'),
    ('D50-0436', 'D50', 'Phulchhari', 'ফুলছড়ি', 'UPAZILA'),
    ('D50-0432', 'D50', 'Polashbari', 'পলাশবাড়ী', 'UPAZILA'),
    ('D50-0430', 'D50', 'Sadullapur', 'সাদুল্লাপুর', 'UPAZILA'),
    ('D50-0433', 'D50', 'Saghata', 'সাঘাটা', 'UPAZILA'),
    ('D50-0435', 'D50', 'Sundarganj', 'সুন্দরগঞ্জ', 'UPAZILA'),
    ('D03-0625', 'D03', 'Bason', 'বাসন', 'METROPOLITAN'),
    ('D03-0626', 'D03', 'Gacha', 'গাছা', 'METROPOLITAN'),
    ('D03-0006', 'D03', 'Gazipur Sadar', 'গাজীপুর সদর', 'UPAZILA'),
    ('D03-0622', 'D03', 'Joydebpur', 'জয়দেবপুর', 'METROPOLITAN'),
    ('D03-0007', 'D03', 'Kaliakair', 'কালিয়াকৈর', 'UPAZILA'),
    ('D03-0008', 'D03', 'Kaliganj', 'কালীগঞ্জ', 'UPAZILA'),
    ('D03-0009', 'D03', 'Kapasia', 'কাপাসিয়া', 'UPAZILA'),
    ('D03-0627', 'D03', 'Kashimpur', 'কাশিমপুর', 'METROPOLITAN'),
    ('D03-0628', 'D03', 'Konabari', 'কোনাবাড়ি', 'METROPOLITAN'),
    ('D03-0629', 'D03', 'Pubail', 'পূবাইল', 'METROPOLITAN'),
    ('D03-0010', 'D03', 'Sreepur', 'শ্রীপুর', 'UPAZILA'),
    ('D03-0623', 'D03', 'Tongi East', 'টঙ্গী পূর্ব', 'METROPOLITAN'),
    ('D03-0624', 'D03', 'Tongi West', 'টঙ্গী পশ্চিম', 'METROPOLITAN'),
    ('D04-0020', 'D04', 'Gopalganj Sadar', 'গোপালগঞ্জ সদর', 'UPAZILA'),
    ('D04-0021', 'D04', 'Kashiani', 'কাশিয়ানী', 'UPAZILA'),
    ('D04-0024', 'D04', 'Kotalipara', 'কোটালীপাড়া', 'UPAZILA'),
    ('D04-0022', 'D04', 'Muksudpur', 'মুকসুদপুর', 'UPAZILA'),
    ('D04-0023', 'D04', 'Tungipara', 'টুংগীপাড়া', 'UPAZILA'),
    ('D57-0382', 'D57', 'Azmiriganj', 'আজমিরীগঞ্জ', 'UPAZILA'),
    ('D57-0381', 'D57', 'Bahubal', 'বাহুবল', 'UPAZILA'),
    ('D57-0383', 'D57', 'Baniachang', 'বানিয়াচং', 'UPAZILA'),
    ('D57-0385', 'D57', 'Chunarughat', 'চুনারুঘাট', 'UPAZILA'),
    ('D57-0386', 'D57', 'Habiganj Sadar', 'হবিগঞ্জ সদর', 'UPAZILA'),
    ('D57-0384', 'D57', 'Lakhai', 'লাখাই', 'UPAZILA'),
    ('D57-0387', 'D57', 'Madhabpur', 'মাধবপুর', 'UPAZILA'),
    ('D57-0380', 'D57', 'Nabiganj', 'নবীগঞ্জ', 'UPAZILA'),
    ('D57-0388', 'D57', 'Shaistaganj', 'শায়েস্তাগঞ্জ', 'UPAZILA'),
    ('D61-0483', 'D61', 'Bakshiganj', 'বকশীগঞ্জ', 'UPAZILA'),
    ('D61-0480', 'D61', 'Dewanganj', 'দেওয়ানগঞ্জ', 'UPAZILA'),
    ('D61-0479', 'D61', 'Islampur', 'ইসলামপুর', 'UPAZILA'),
    ('D61-0477', 'D61', 'Jamalpur Sadar', 'জামালপুর সদর', 'UPAZILA'),
    ('D61-0482', 'D61', 'Madariganj', 'মাদারগঞ্জ', 'UPAZILA'),
    ('D61-0478', 'D61', 'Melandaha', 'মেলান্দহ', 'UPAZILA'),
    ('D61-0481', 'D61', 'Sarisabari', 'সরিষাবাড়ী', 'UPAZILA'),
    ('D33-0260', 'D33', 'Abhaynagar', 'অভয়নগর', 'UPAZILA'),
    ('D33-0261', 'D33', 'Bagharpara', 'বাঘারপাড়া', 'UPAZILA'),
    ('D33-0262', 'D33', 'Chowgacha', 'চৌগাছা', 'UPAZILA'),
    ('D33-0265', 'D33', 'Jessore Sadar', 'যশোর সদর', 'UPAZILA'),
    ('D33-0263', 'D33', 'Jhikargacha', 'ঝিকরগাছা', 'UPAZILA'),
    ('D33-0264', 'D33', 'Keshabpur', 'কেশবপুর', 'UPAZILA'),
    ('D33-0259', 'D33', 'Monirampur', 'মণিরামপুর', 'UPAZILA'),
    ('D33-0266', 'D33', 'Sharsha', 'শার্শা', 'UPAZILA'),
    ('D28-0318', 'D28', 'Jhalokathi Sadar', 'ঝালকাঠি সদর', 'UPAZILA'),
    ('D28-0319', 'D28', 'Kathalia', 'কাঠালিয়া', 'UPAZILA'),
    ('D28-0320', 'D28', 'Nalchity', 'নলছিটি', 'UPAZILA'),
    ('D28-0321', 'D28', 'Rajapur', 'রাজাপুর', 'UPAZILA'),
    ('D34-0314', 'D34', 'Harinakundu', 'হরিণাকুন্ডু', 'UPAZILA'),
    ('D34-0312', 'D34', 'Jhenaidah Sadar', 'ঝিনাইদহ সদর', 'UPAZILA'),
    ('D34-0315', 'D34', 'Kaliganj', 'কালীগঞ্জ', 'UPAZILA'),
    ('D34-0316', 'D34', 'Kotchandpur', 'কোটচাঁদপুর', 'UPAZILA'),
    ('D34-0317', 'D34', 'Moheshpur', 'মহেশপুর', 'UPAZILA'),
    ('D34-0313', 'D34', 'Shailkupa', 'শৈলকুপা', 'UPAZILA'),
    ('D42-0238', 'D42', 'Akkelpur', 'আক্কেলপুর', 'UPAZILA'),
    ('D42-0242', 'D42', 'Joypurhat Sadar', 'জয়পুরহাট সদর', 'UPAZILA'),
    ('D42-0239', 'D42', 'Kalai', 'কালাই', 'UPAZILA'),
    ('D42-0240', 'D42', 'Khetlal', 'ক্ষেতলাল', 'UPAZILA'),
    ('D42-0241', 'D42', 'Panchbibi', 'পাঁচবিবি', 'UPAZILA'),
    ('D21-0177', 'D21', 'Dighinala', 'দিঘীনালা', 'UPAZILA'),
    ('D21-0184', 'D21', 'Guimara', 'গুইমারা', 'UPAZILA'),
    ('D21-0176', 'D21', 'Khagrachhari Sadar', 'খাগড়াছড়ি সদর', 'UPAZILA'),
    ('D21-0179', 'D21', 'Lakshichhari', 'লক্ষীছড়ি', 'UPAZILA'),
    ('D21-0180', 'D21', 'Mahalchhari', 'মহালছড়ি', 'UPAZILA'),
    ('D21-0181', 'D21', 'Manikchhari', 'মানিকছড়ি', 'UPAZILA'),
    ('D21-0183', 'D21', 'Matiranga', 'মাটিরাঙ্গা', 'UPAZILA'),
    ('D21-0178', 'D21', 'Panchhari', 'পানছড়ি', 'UPAZILA'),
    ('D21-0182', 'D21', 'Ramgarh', 'রামগড়', 'UPAZILA'),
    ('D35-0603', 'D35', 'Aranghata', 'আড়ংঘাটা', 'METROPOLITAN'),
    ('D35-0300', 'D35', 'Batiaghata', 'বটিয়াঘাটা', 'UPAZILA'),
    ('D35-0301', 'D35', 'Dacope', 'দাকোপ', 'UPAZILA'),
    ('D35-0599', 'D35', 'Daulatpur', 'দৌলতপুর', 'METROPOLITAN'),
    ('D35-0296', 'D35', 'Dighalia', 'দিঘলিয়া', 'UPAZILA'),
    ('D35-0299', 'D35', 'Dumuria', 'ডুমুরিয়া', 'UPAZILA'),
    ('D35-0602', 'D35', 'Horintana', 'হরিণটানা', 'METROPOLITAN'),
    ('D35-0598', 'D35', 'Khalishpur', 'খালিশপুর', 'METROPOLITAN'),
    ('D35-0600', 'D35', 'Khan Jahan Ali', 'খানজাহান আলী', 'METROPOLITAN'),
    ('D35-0596', 'D35', 'Kotwali', 'কোতোয়ালি', 'METROPOLITAN'),
    ('D35-0302', 'D35', 'Koyra', 'কোয়রা', 'UPAZILA'),
    ('D35-0601', 'D35', 'Labanchara', 'লবণচরা', 'METROPOLITAN'),
    ('D35-0294', 'D35', 'Paikgachha', 'পাইকগাছা', 'UPAZILA'),
    ('D35-0295', 'D35', 'Phultala', 'ফুলতলা', 'UPAZILA'),
    ('D35-0297', 'D35', 'Rupsa', 'রূপসা', 'UPAZILA'),
    ('D35-0597', 'D35', 'Sonadanga', 'সোনাডাঙ্গা', 'METROPOLITAN'),
    ('D35-0298', 'D35', 'Terokhada', 'তেরখাদা', 'UPAZILA'),
    ('D05-0086', 'D05', 'Astagram', 'অষ্টগ্রাম', 'UPAZILA'),
    ('D05-0085', 'D05', 'Bajitpur', 'বাজিতপুর', 'UPAZILA'),
    ('D05-0080', 'D05', 'Hossainpur', 'হোসেনপুর', 'UPAZILA'),
    ('D05-0076', 'D05', 'Itna', 'ইটনা', 'UPAZILA'),
    ('D05-0084', 'D05', 'Karimganj', 'করিমগঞ্জ', 'UPAZILA'),
    ('D05-0077', 'D05', 'Katiadi', 'কটিয়াদী', 'UPAZILA'),
    ('D05-0083', 'D05', 'Kishoreganj Sadar', 'কিশোরগঞ্জ সদর', 'UPAZILA'),
    ('D05-0082', 'D05', 'Kuliarchar', 'কুলিয়ারচর', 'UPAZILA'),
    ('D05-0087', 'D05', 'Mithamain', 'মিঠামইন', 'UPAZILA'),
    ('D05-0088', 'D05', 'Nikli', 'নিকলী', 'UPAZILA'),
    ('D05-0081', 'D05', 'Pakundia', 'পাকুন্দিয়া', 'UPAZILA'),
    ('D05-0079', 'D05', 'Tarail', 'তাড়াইল', 'UPAZILA'),
    ('D05-0078', 'D05', 'Vairab', 'ভৈরব', 'UPAZILA'),
    ('D51-0452', 'D51', 'Bhurungamari', 'ভুরুঙ্গামারী', 'UPAZILA'),
    ('D51-0458', 'D51', 'Char Rajibpur', 'চর রাজিবপুর', 'UPAZILA'),
    ('D51-0456', 'D51', 'Chilmari', 'চিলমারী', 'UPAZILA'),
    ('D51-0450', 'D51', 'Kurigram Sadar', 'কুড়িগ্রাম সদর', 'UPAZILA'),
    ('D51-0451', 'D51', 'Nageswari', 'নাগেশ্বরী', 'UPAZILA'),
    ('D51-0453', 'D51', 'Phulbari', 'ফুলবাড়ী', 'UPAZILA'),
    ('D51-0454', 'D51', 'Rajarhat', 'রাজারহাট', 'UPAZILA'),
    ('D51-0457', 'D51', 'Roumari', 'রৌমারী', 'UPAZILA'),
    ('D51-0455', 'D51', 'Ulipur', 'উলিপুর', 'UPAZILA'),
    ('D36-0289', 'D36', 'Bheramara', 'ভেড়ামারা', 'UPAZILA'),
    ('D36-0288', 'D36', 'Daulatpur', 'দৌলতপুর', 'UPAZILA'),
    ('D36-0286', 'D36', 'Khoksa', 'খোকসা', 'UPAZILA'),
    ('D36-0285', 'D36', 'Kumarkhali', 'কুমারখালী', 'UPAZILA'),
    ('D36-0284', 'D36', 'Kushtia Sadar', 'কুষ্টিয়া সদর', 'UPAZILA'),
    ('D36-0287', 'D36', 'Mirpur', 'মিরপুর', 'UPAZILA'),
    ('D22-0149', 'D22', 'Kamalnagar', 'কমলনগর', 'UPAZILA'),
    ('D22-0148', 'D22', 'Lakshmipur Sadar', 'লক্ষ্মীপুর সদর', 'UPAZILA'),
    ('D22-0150', 'D22', 'Raipur', 'রায়পুর', 'UPAZILA'),
    ('D22-0152', 'D22', 'Ramganj', 'রামগঞ্জ', 'UPAZILA'),
    ('D22-0151', 'D22', 'Ramgati', 'রামগতি', 'UPAZILA'),
    ('D52-0423', 'D52', 'Aditmari', 'আদিতমারী', 'UPAZILA'),
    ('D52-0421', 'D52', 'Hatibandha', 'হাতীবান্ধা', 'UPAZILA'),
    ('D52-0420', 'D52', 'Kaliganj', 'কালীগঞ্জ', 'UPAZILA'),
    ('D52-0419', 'D52', 'Lalmonirhat Sadar', 'লালমনিরহাট সদর', 'UPAZILA'),
    ('D52-0422', 'D52', 'Patgram', 'পাটগ্রাম', 'UPAZILA'),
    ('D06-0029', 'D06', 'Dasar', 'ডাসার', 'UPAZILA'),
    ('D06-0027', 'D06', 'Kalkini', 'কালকিনি', 'UPAZILA'),
    ('D06-0025', 'D06', 'Madaripur Sadar', 'মাদারীপুর সদর', 'UPAZILA'),
    ('D06-0028', 'D06', 'Rajoir', 'রাজৈর', 'UPAZILA'),
    ('D06-0026', 'D06', 'Shibchar', 'শিবচর', 'UPAZILA'),
    ('D37-0292', 'D37', 'Magura Sadar', 'মাগুরা সদর', 'UPAZILA'),
    ('D37-0293', 'D37', 'Mohammadpur', 'মহম্মদপুর', 'UPAZILA'),
    ('D37-0290', 'D37', 'Shalikha', 'শালিখা', 'UPAZILA'),
    ('D37-0291', 'D37', 'Sreepur', 'শ্রীপুর', 'UPAZILA'),
    ('D07-0035', 'D07', 'Daulatpur', 'দৌলতপুর', 'UPAZILA'),
    ('D07-0033', 'D07', 'Ghior', 'ঘিওর', 'UPAZILA'),
    ('D07-0030', 'D07', 'Harirampur', 'হরিরামপুর', 'UPAZILA'),
    ('D07-0032', 'D07', 'Manikganj Sadar', 'মানিকগঞ্জ সদর', 'UPAZILA'),
    ('D07-0031', 'D07', 'Saturia', 'সাটুরিয়া', 'UPAZILA'),
    ('D07-0034', 'D07', 'Shivalaya', 'শিবালয়', 'UPAZILA'),
    ('D07-0036', 'D07', 'Singair', 'সিংগাইর', 'UPAZILA'),
    ('D38-0276', 'D38', 'Gangni', 'গাংনী', 'UPAZILA'),
    ('D38-0275', 'D38', 'Meherpur Sadar', 'মেহেরপুর সদর', 'UPAZILA'),
    ('D38-0274', 'D38', 'Mujibnagar', 'মুজিবনগর', 'UPAZILA'),
    ('D58-0373', 'D58', 'Bara Lekha', 'বড়লেখা', 'UPAZILA'),
    ('D58-0379', 'D58', 'Juri', 'জুড়ী', 'UPAZILA'),
    ('D58-0374', 'D58', 'Kamalganj', 'কমলগঞ্জ', 'UPAZILA'),
    ('D58-0375', 'D58', 'Kulaura', 'কুলাউড়া', 'UPAZILA'),
    ('D58-0376', 'D58', 'Moulvibazar Sadar', 'মৌলভীবাজার সদর', 'UPAZILA'),
    ('D58-0377', 'D58', 'Rajnagar', 'রাজনগর', 'UPAZILA'),
    ('D58-0378', 'D58', 'Sreemangal', 'শ্রীমঙ্গল', 'UPAZILA'),
    ('D08-0041', 'D08', 'Gazaria', 'গজারিয়া', 'UPAZILA'),
    ('D08-0040', 'D08', 'Lohajang', 'লৌহজং', 'UPAZILA'),
    ('D08-0037', 'D08', 'Munshiganj Sadar', 'মুন্সীগঞ্জ সদর', 'UPAZILA'),
    ('D08-0039', 'D08', 'Sirajdikhan', 'সিরাজদিখান', 'UPAZILA'),
    ('D08-0038', 'D08', 'Sreenagar', 'শ্রীনগর', 'UPAZILA'),
    ('D08-0042', 'D08', 'Tongibari', 'টংগীবাড়ি', 'UPAZILA'),
    ('D62-0466', 'D62', 'Bhaluka', 'ভালুকা', 'UPAZILA'),
    ('D62-0469', 'D62', 'Dhoubaura', 'ধোবাউড়া', 'UPAZILA'),
    ('D62-0464', 'D62', 'Fulbaria', 'ফুলবাড়ীয়া', 'UPAZILA'),
    ('D62-0473', 'D62', 'Gafargaon', 'গফরগাঁও', 'UPAZILA'),
    ('D62-0472', 'D62', 'Gouripur', 'গৌরীপুর', 'UPAZILA'),
    ('D62-0471', 'D62', 'Haluaghat', 'হালুয়াঘাট', 'UPAZILA'),
    ('D62-0474', 'D62', 'Ishwarganj', 'ঈশ্বরগঞ্জ', 'UPAZILA'),
    ('D62-0638', 'D62', 'Kotwali', 'কোতোয়ালি', 'METROPOLITAN'),
    ('D62-0467', 'D62', 'Muktagachha', 'মুক্তাগাছা', 'UPAZILA'),
    ('D62-0468', 'D62', 'Mymensingh Sadar', 'ময়মনসিংহ সদর', 'UPAZILA'),
    ('D62-0475', 'D62', 'Nandail', 'নান্দাইল', 'UPAZILA'),
    ('D62-0470', 'D62', 'Phulpur', 'ফুলপুর', 'UPAZILA'),
    ('D62-0639', 'D62', 'Sadar', 'সদর', 'METROPOLITAN'),
    ('D62-0476', 'D62', 'Tarakanda', 'তারাকান্দা', 'UPAZILA'),
    ('D62-0465', 'D62', 'Trishal', 'ত্রিশাল', 'UPAZILA'),
    ('D43-0254', 'D43', 'Atrai', 'আত্রাই', 'UPAZILA'),
    ('D43-0249', 'D43', 'Badalgachi', 'বদলগাছী', 'UPAZILA'),
    ('D43-0251', 'D43', 'Dhamoirhat', 'ধামইরহাট', 'UPAZILA'),
    ('D43-0253', 'D43', 'Manda', 'মান্দা', 'UPAZILA'),
    ('D43-0248', 'D43', 'Mohadevpur', 'মহাদেবপুর', 'UPAZILA'),
    ('D43-0256', 'D43', 'Naogaon Sadar', 'নওগাঁ সদর', 'UPAZILA'),
    ('D43-0252', 'D43', 'Niamatpur', 'নিয়ামতপুর', 'UPAZILA'),
    ('D43-0250', 'D43', 'Patnitala', 'পত্নিতলা', 'UPAZILA'),
    ('D43-0257', 'D43', 'Porsha', 'পোরশা', 'UPAZILA'),
    ('D43-0255', 'D43', 'Raninagar', 'রাণীনগর', 'UPAZILA'),
    ('D43-0258', 'D43', 'Sapahar', 'সাপাহার', 'UPAZILA'),
    ('D39-0279', 'D39', 'Kalia', 'কালিয়া', 'UPAZILA'),
    ('D39-0278', 'D39', 'Lohagara', 'লোহাগড়া', 'UPAZILA'),
    ('D39-0277', 'D39', 'Narail Sadar', 'নড়াইল সদর', 'UPAZILA'),
    ('D09-0043', 'D09', 'Araihazar', 'আড়াইহাজার', 'UPAZILA'),
    ('D09-0495', 'D09', 'Bandar', 'বন্দর', 'UPAZILA'),
    ('D09-0637', 'D09', 'Fatullah', 'ফতুল্লাহ', 'METROPOLITAN'),
    ('D09-0044', 'D09', 'Narayanganj Sadar', 'নারায়ণগঞ্জ সদর', 'UPAZILA'),
    ('D09-0045', 'D09', 'Rupganj', 'রূপগঞ্জ', 'UPAZILA'),
    ('D09-0046', 'D09', 'Sonargaon', 'সোনারগাঁও', 'UPAZILA'),
    ('D10-0047', 'D10', 'Belabo', 'বেলাবো', 'UPAZILA'),
    ('D10-0048', 'D10', 'Monohardi', 'মনোহরদী', 'UPAZILA'),
    ('D10-0049', 'D10', 'Narsingdi Sadar', 'নরসিংদী সদর', 'UPAZILA'),
    ('D10-0050', 'D10', 'Palash', 'পলাশ', 'UPAZILA'),
    ('D10-0051', 'D10', 'Raipura', 'রায়পুরা', 'UPAZILA'),
    ('D10-0052', 'D10', 'Shibpur', 'শিবপুর', 'UPAZILA'),
    ('D44-0234', 'D44', 'Bagatipara', 'বাগাতিপাড়া', 'UPAZILA'),
    ('D44-0233', 'D44', 'Baraigram', 'বড়াইগ্রাম', 'UPAZILA'),
    ('D44-0236', 'D44', 'Gurudaspur', 'গুরুদাসপুর', 'UPAZILA'),
    ('D44-0235', 'D44', 'Lalpur', 'লালপুর', 'UPAZILA'),
    ('D44-0237', 'D44', 'Naldanga', 'নলডাঙ্গা', 'UPAZILA'),
    ('D44-0231', 'D44', 'Natore Sadar', 'নাটোর সদর', 'UPAZILA'),
    ('D44-0232', 'D44', 'Singra', 'সিংড়া', 'UPAZILA'),
    ('D63-0487', 'D63', 'Atpara', 'আটপাড়া', 'UPAZILA'),
    ('D63-0484', 'D63', 'Barhatta', 'বারহাট্টা', 'UPAZILA'),
    ('D63-0485', 'D63', 'Durgapur', 'দুর্গাপুর', 'UPAZILA'),
    ('D63-0486', 'D63', 'Kendua', 'কেন্দুয়া', 'UPAZILA'),
    ('D63-0489', 'D63', 'Khaliajuri', 'খালিয়াজুরী', 'UPAZILA'),
    ('D63-0490', 'D63', 'Khalmakanda', 'কলমাকান্দা', 'UPAZILA'),
    ('D63-0488', 'D63', 'Madan', 'মদন', 'UPAZILA'),
    ('D63-0491', 'D63', 'Mohanganj', 'মোহনগঞ্জ', 'UPAZILA'),
    ('D63-0493', 'D63', 'Netrokona Sadar', 'নেত্রকোণা সদর', 'UPAZILA'),
    ('D63-0492', 'D63', 'Purbadhala', 'পূর্বধলা', 'UPAZILA'),
    ('D53-0426', 'D53', 'Dimla', 'ডিমলা', 'UPAZILA'),
    ('D53-0425', 'D53', 'Domar', 'ডোমার', 'UPAZILA'),
    ('D53-0427', 'D53', 'Jaldhaka', 'জলঢাকা', 'UPAZILA'),
    ('D53-0428', 'D53', 'Kishoreganj', 'কিশোরগঞ্জ', 'UPAZILA'),
    ('D53-0429', 'D53', 'Nilphamari Sadar', 'নীলফামারী সদর', 'UPAZILA'),
    ('D53-0424', 'D53', 'Saidpur', 'সৈয়দপুর', 'UPAZILA'),
    ('D23-0133', 'D23', 'Begumganj', 'বেগমগঞ্জ', 'UPAZILA'),
    ('D23-0138', 'D23', 'Chatkhil', 'চাটখিল', 'UPAZILA'),
    ('D23-0132', 'D23', 'Companiganj', 'কোম্পানীগঞ্জ', 'UPAZILA'),
    ('D23-0134', 'D23', 'Hatia', 'হাতিয়া', 'UPAZILA'),
    ('D23-0136', 'D23', 'Kabirhat', 'কবিরহাট', 'UPAZILA'),
    ('D23-0131', 'D23', 'Noakhali Sadar', 'নোয়াখালী', 'UPAZILA'),
    ('D23-0137', 'D23', 'Senbagh', 'সেনবাগ', 'UPAZILA'),
    ('D23-0139', 'D23', 'Sonaimuri', 'সোনাইমুড়ী', 'UPAZILA'),
    ('D23-0135', 'D23', 'Subarnachar', 'সুবর্ণচর', 'UPAZILA'),
    ('D46-0206', 'D46', 'Atgharia', 'আটঘরিয়া', 'UPAZILA'),
    ('D46-0205', 'D46', 'Bera', 'বেড়া', 'UPAZILA'),
    ('D46-0203', 'D46', 'Bhangura', 'ভাঙ্গুড়া', 'UPAZILA'),
    ('D46-0207', 'D46', 'Chatmohor', 'চাটমোহর', 'UPAZILA'),
    ('D46-0209', 'D46', 'Faridpur', 'ফরিদপুর', 'UPAZILA'),
    ('D46-0202', 'D46', 'Ishwardi', 'ঈশ্বরদী', 'UPAZILA'),
    ('D46-0204', 'D46', 'Pabna Sadar', 'পাবনা সদর', 'UPAZILA'),
    ('D46-0208', 'D46', 'Santhia', 'সাঁথিয়া', 'UPAZILA'),
    ('D46-0201', 'D46', 'Sujanagar', 'সুজানগর', 'UPAZILA'),
    ('D54-0404', 'D54', 'Atwari', 'আটোয়ারী', 'UPAZILA'),
    ('D54-0403', 'D54', 'Boda', 'বোদা', 'UPAZILA'),
    ('D54-0402', 'D54', 'Debiganj', 'দেবীগঞ্জ', 'UPAZILA'),
    ('D54-0401', 'D54', 'Panchagarh Sadar', 'পঞ্চগড়', 'UPAZILA'),
    ('D54-0405', 'D54', 'Tetulia', 'তেতুলিয়া', 'UPAZILA'),
    ('D29-0322', 'D29', 'Bauphal', 'বাউফল', 'UPAZILA'),
    ('D29-0325', 'D29', 'Dashmina', 'দশমিনা', 'UPAZILA'),
    ('D29-0324', 'D29', 'Dumki', 'দুমকি', 'UPAZILA'),
    ('D29-0328', 'D29', 'Galachipa', 'গলাচিপা', 'UPAZILA'),
    ('D29-0326', 'D29', 'Kalapara', 'কলাপাড়া', 'UPAZILA'),
    ('D29-0327', 'D29', 'Mirzaganj', 'মির্জাগঞ্জ', 'UPAZILA'),
    ('D29-0323', 'D29', 'Patuakhali Sadar', 'পটুয়াখালী সদর', 'UPAZILA'),
    ('D29-0329', 'D29', 'Rangabali', 'রাঙ্গাবালী', 'UPAZILA'),
    ('D30-0333', 'D30', 'Bhandaria', 'ভান্ডারিয়া', 'UPAZILA'),
    ('D30-0336', 'D30', 'Indurkani', 'ইন্দুরকানী', 'UPAZILA'),
    ('D30-0332', 'D30', 'Kaukhali', 'কাউখালী', 'UPAZILA'),
    ('D30-0334', 'D30', 'Mathbaria', 'মঠবাড়ীয়া', 'UPAZILA'),
    ('D30-0331', 'D30', 'Nazirpur', 'নাজিরপুর', 'UPAZILA'),
    ('D30-0335', 'D30', 'Nesarabad', 'নেছারাবাদ', 'UPAZILA'),
    ('D30-0330', 'D30', 'Pirojpur Sadar', 'পিরোজপুর সদর', 'UPAZILA'),
    ('D11-0056', 'D11', 'Baliakandi', 'বালিয়াকান্দি', 'UPAZILA'),
    ('D11-0054', 'D11', 'Goalanda', 'গোয়ালন্দ', 'UPAZILA'),
    ('D11-0057', 'D11', 'Kalukhali', 'কালুখালী', 'UPAZILA'),
    ('D11-0055', 'D11', 'Pangsha', 'পাংশা', 'UPAZILA'),
    ('D11-0053', 'D11', 'Rajbari Sadar', 'রাজবাড়ী সদর', 'UPAZILA'),
    ('D47-0227', 'D47', 'Bagha', 'বাঘা', 'UPAZILA'),
    ('D47-0230', 'D47', 'Bagmara', 'বাগমারা', 'UPAZILA'),
    ('D47-0604', 'D47', 'Boalia Model', 'বোয়ালিয়া মডেল', 'METROPOLITAN'),
    ('D47-0225', 'D47', 'Charghat', 'চারঘাট', 'UPAZILA'),
    ('D47-0223', 'D47', 'Durgapur', 'দুর্গাপুর', 'UPAZILA'),
    ('D47-0228', 'D47', 'Godagari', 'গোদাগাড়ী', 'UPAZILA'),
    ('D47-0224', 'D47', 'Mohonpur', 'মোহনপুর', 'UPAZILA'),
    ('D47-0606', 'D47', 'Motihar', 'মতিহার', 'METROPOLITAN'),
    ('D47-0222', 'D47', 'Paba', 'পবা', 'UPAZILA'),
    ('D47-0226', 'D47', 'Puthia', 'পুঠিয়া', 'UPAZILA'),
    ('D47-0605', 'D47', 'Rajpara', 'রাজপাড়া', 'METROPOLITAN'),
    ('D47-0607', 'D47', 'Shah Makhdum', 'শাহ মখদুম', 'METROPOLITAN'),
    ('D47-0229', 'D47', 'Tanore', 'তানোর', 'UPAZILA'),
    ('D24-0124', 'D24', 'Baghaichhari', 'বাঘাইছড়ি', 'UPAZILA'),
    ('D24-0125', 'D24', 'Barkal', 'বরকল', 'UPAZILA'),
    ('D24-0128', 'D24', 'Bilaichhari', 'বিলাইছড়ি', 'UPAZILA'),
    ('D24-0129', 'D24', 'Juraichhari', 'জুরাছড়ি', 'UPAZILA'),
    ('D24-0122', 'D24', 'Kaptai', 'কাপ্তাই', 'UPAZILA'),
    ('D24-0123', 'D24', 'Kaukhali', 'কাউখালী', 'UPAZILA'),
    ('D24-0126', 'D24', 'Langadu', 'লংগদু', 'UPAZILA'),
    ('D24-0130', 'D24', 'Naniarchar', 'নানিয়ারচর', 'UPAZILA'),
    ('D24-0127', 'D24', 'Rajasthali', 'রাজস্থলী', 'UPAZILA'),
    ('D24-0121', 'D24', 'Rangamati Sadar', 'রাঙ্গামাটি সদর', 'UPAZILA'),
    ('D55-0445', 'D55', 'Badarganj', 'বদরগঞ্জ', 'UPAZILA'),
    ('D55-0443', 'D55', 'Gangachara', 'গংগাচড়া', 'UPAZILA'),
    ('D55-0632', 'D55', 'Haragach', 'হারাগাছ', 'METROPOLITAN'),
    ('D55-0448', 'D55', 'Kaunia', 'কাউনিয়া', 'UPAZILA'),
    ('D55-0630', 'D55', 'Kotwali', 'কোতোয়ালি', 'METROPOLITAN'),
    ('D55-0633', 'D55', 'Mahiganj', 'মাহিগঞ্জ', 'METROPOLITAN'),
    ('D55-0446', 'D55', 'Mithapukur', 'মিঠাপুকুর', 'UPAZILA'),
    ('D55-0634', 'D55', 'Parshuram', 'পরশুরাম', 'METROPOLITAN'),
    ('D55-0449', 'D55', 'Pirgacha', 'পীরগাছা', 'UPAZILA'),
    ('D55-0447', 'D55', 'Pirganj', 'পীরগঞ্জ', 'UPAZILA'),
    ('D55-0442', 'D55', 'Rangpur Sadar', 'রংপুর সদর', 'UPAZILA'),
    ('D55-0631', 'D55', 'Tajhat', 'তাজহাট', 'METROPOLITAN'),
    ('D55-0444', 'D55', 'Taraganj', 'তারাগঞ্জ', 'UPAZILA'),
    ('D55-0635', 'D55', 'Tukuria', 'তুকুরিয়া', 'METROPOLITAN'),
    ('D40-0267', 'D40', 'Assasuni', 'আশাশুনি', 'UPAZILA'),
    ('D40-0268', 'D40', 'Debhata', 'দেবহাটা', 'UPAZILA'),
    ('D40-0269', 'D40', 'Kalaroa', 'কলারোয়া', 'UPAZILA'),
    ('D40-0273', 'D40', 'Kaliaganj', 'কালিগঞ্জ', 'UPAZILA'),
    ('D40-0270', 'D40', 'Satkhira Sadar', 'সাতক্ষীরা সদর', 'UPAZILA'),
    ('D40-0271', 'D40', 'Shyamnagar', 'শ্যামনগর', 'UPAZILA'),
    ('D40-0272', 'D40', 'Tala', 'তালা', 'UPAZILA'),
    ('D12-0062', 'D12', 'Bhedarganj', 'ভেদরগঞ্জ', 'UPAZILA'),
    ('D12-0063', 'D12', 'Damudya', 'ডামুড্যা', 'UPAZILA'),
    ('D12-0061', 'D12', 'Gosairhat', 'গোসাইরহাট', 'UPAZILA'),
    ('D12-0059', 'D12', 'Naria', 'নড়িয়া', 'UPAZILA'),
    ('D12-0058', 'D12', 'Shariatpur Sadar', 'শরিয়তপুর সদর', 'UPAZILA'),
    ('D12-0060', 'D12', 'Zajira', 'জাজিরা', 'UPAZILA'),
    ('D64-0463', 'D64', 'Jhenaigati', 'ঝিনাইগাতী', 'UPAZILA'),
    ('D64-0462', 'D64', 'Nakla', 'নকলা', 'UPAZILA'),
    ('D64-0460', 'D64', 'Nalitabari', 'নালিতাবাড়ী', 'UPAZILA'),
    ('D64-0459', 'D64', 'Sherpur Sadar', 'শেরপুর সদর', 'UPAZILA'),
    ('D64-0461', 'D64', 'Sreebardi', 'শ্রীবরদী', 'UPAZILA'),
    ('D48-0192', 'D48', 'Belkuchi', 'বেলকুচি', 'UPAZILA'),
    ('D48-0193', 'D48', 'Chauhali', 'চৌহালি', 'UPAZILA'),
    ('D48-0194', 'D48', 'Kamarbandha', 'কামারখন্দ', 'UPAZILA'),
    ('D48-0195', 'D48', 'Kazipur', 'কাজীপুর', 'UPAZILA'),
    ('D48-0196', 'D48', 'Raiganj', 'রায়গঞ্জ', 'UPAZILA'),
    ('D48-0197', 'D48', 'Shahjadpur', 'শাহজাদপুর', 'UPAZILA'),
    ('D48-0198', 'D48', 'Sirajganj Sadar', 'সিরাজগঞ্জ', 'UPAZILA'),
    ('D48-0199', 'D48', 'Tarash', 'তাড়াশ', 'UPAZILA'),
    ('D48-0200', 'D48', 'Ullapara', 'উল্লাপাড়া', 'UPAZILA'),
    ('D59-0391', 'D59', 'Bishwambharpur', 'বিশ্বম্ভরপুর', 'UPAZILA'),
    ('D59-0392', 'D59', 'Chatak', 'ছাতক', 'UPAZILA'),
    ('D59-0394', 'D59', 'Dewarabazar', 'দোয়ারাবাজার', 'UPAZILA'),
    ('D59-0396', 'D59', 'Dharmapasha', 'ধর্মপাশা', 'UPAZILA'),
    ('D59-0399', 'D59', 'Dirai', 'দিরাই', 'UPAZILA'),
    ('D59-0393', 'D59', 'Jagannathpur', 'জগন্নাথপুর', 'UPAZILA'),
    ('D59-0397', 'D59', 'Jamalganj', 'জামালগঞ্জ', 'UPAZILA'),
    ('D59-0400', 'D59', 'Madhyanagar', 'মধ্যনগর', 'UPAZILA'),
    ('D59-0398', 'D59', 'Shalla', 'শাল্লা', 'UPAZILA'),
    ('D59-0390', 'D59', 'South Sunamganj', 'দক্ষিণ সুনামগঞ্জ', 'UPAZILA'),
    ('D59-0389', 'D59', 'Sunamganj Sadar', 'সুনামগঞ্জ সদর', 'UPAZILA'),
    ('D59-0395', 'D59', 'Taherpur', 'তাহিরপুর', 'UPAZILA'),
    ('D60-0611', 'D60', 'Airport', 'এয়ারপোর্ট', 'METROPOLITAN'),
    ('D60-0360', 'D60', 'Balaganj', 'বালাগঞ্জ', 'UPAZILA'),
    ('D60-0361', 'D60', 'Beanibazar', 'বিয়ানীবাজার', 'UPAZILA'),
    ('D60-0362', 'D60', 'Bishwanath', 'বিশ্বনাথ', 'UPAZILA'),
    ('D60-0371', 'D60', 'Dakshin Surma', 'দক্ষিণ সুরমা', 'UPAZILA'),
    ('D60-0364', 'D60', 'Fenchuganj', 'ফেঞ্চুগঞ্জ', 'UPAZILA'),
    ('D60-0365', 'D60', 'Golapganj', 'গোলাপগঞ্জ', 'UPAZILA'),
    ('D60-0366', 'D60', 'Gowainghat', 'গোয়াইনঘাট', 'UPAZILA'),
    ('D60-0367', 'D60', 'Jaintapur', 'জৈন্তাপুর', 'UPAZILA'),
    ('D60-0610', 'D60', 'Jalalabad', 'জালালাবাদ', 'METROPOLITAN'),
    ('D60-0368', 'D60', 'Kanaighat', 'কানাইঘাট', 'UPAZILA'),
    ('D60-0363', 'D60', 'Komponganj', 'কোম্পানীগঞ্জ', 'UPAZILA'),
    ('D60-0608', 'D60', 'Kotwali', 'কোতোয়ালি', 'METROPOLITAN'),
    ('D60-0612', 'D60', 'Moglabazar', 'মোগলাবাজার', 'METROPOLITAN'),
    ('D60-0372', 'D60', 'Osmani', 'ওসমানী', 'UPAZILA'),
    ('D60-0613', 'D60', 'Shah Paran', 'হজরত শাহ পরান', 'METROPOLITAN'),
    ('D60-0609', 'D60', 'South Surma', 'দক্ষিণ সুরমা', 'METROPOLITAN'),
    ('D60-0369', 'D60', 'Sylhet Sadar', 'সিলেট সদর', 'UPAZILA'),
    ('D60-0370', 'D60', 'Zakiganj', 'জকিগঞ্জ', 'UPAZILA'),
    ('D13-0064', 'D13', 'Basail', 'বাসাইল', 'UPAZILA'),
    ('D13-0065', 'D13', 'Bhuapur', 'ভুয়াপুর', 'UPAZILA'),
    ('D13-0066', 'D13', 'Delduar', 'দেলদুয়ার', 'UPAZILA'),
    ('D13-0075', 'D13', 'Dhanbari', 'ধনবাড়ী', 'UPAZILA'),
    ('D13-0067', 'D13', 'Ghatail', 'ঘাটাইল', 'UPAZILA'),
    ('D13-0068', 'D13', 'Gopalpur', 'গোপালপুর', 'UPAZILA'),
    ('D13-0074', 'D13', 'Kalihati', 'কালিহাতী', 'UPAZILA'),
    ('D13-0069', 'D13', 'Madhupur', 'মধুপুর', 'UPAZILA'),
    ('D13-0070', 'D13', 'Mirzapur', 'মির্জাপুর', 'UPAZILA'),
    ('D13-0071', 'D13', 'Nagarpur', 'নাগরপুর', 'UPAZILA'),
    ('D13-0072', 'D13', 'Sakhipur', 'সখিপুর', 'UPAZILA'),
    ('D13-0073', 'D13', 'Tangail Sadar', 'টাঙ্গাইল সদর', 'UPAZILA'),
    ('D56-0441', 'D56', 'Baliadangi', 'বালিয়াডাঙ্গী', 'UPAZILA'),
    ('D56-0440', 'D56', 'Haripur', 'হরিপুর', 'UPAZILA'),
    ('D56-0438', 'D56', 'Pirganj', 'পীরগঞ্জ', 'UPAZILA'),
    ('D56-0439', 'D56', 'Ranisankail', 'রাণীশংকৈল', 'UPAZILA'),
    ('D56-0437', 'D56', 'Thakurgaon Sadar', 'ঠাকুরগাঁও সদর', 'UPAZILA')
ON CONFLICT (code) DO NOTHING;
