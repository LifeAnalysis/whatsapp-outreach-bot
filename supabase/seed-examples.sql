-- Example message variations (customize for your use case)
-- Run after supabase/schema.sql

insert into public.message_variations (name, text) values
  ('Intro A', 'Hi! I came across your business online and wanted to reach out. Is this a good time to chat?'),
  ('Intro B', 'Hello — I found your contact details and thought you might be interested in what we do. Open to a quick message?'),
  ('Intro C', 'Hey there! I wanted to introduce myself and see if we might be able to help. Would love to hear back if relevant.')
on conflict do nothing;

-- Example recipients (replace with your leads)
-- Phone format: country code + number, digits only, no '+'
-- insert into public.recipients (phone, status) values
--   ('15551234567', 'pending'),
--   ('15559876543', 'pending');
