export const origin = 'https://clinicgrid.tech'
export const pages = new Map([
  ['/', {
    title: 'ClinicGrid | Find Doctors & Book Appointments in India',
    description: 'Find verified doctors by specialty and location in India. Compare consultation fees and book an in-clinic visit or video consultation with ClinicGrid.',
  }],
  ['/discover', {
    title: 'Search Doctors by Specialty, Location & Date | ClinicGrid',
    description: 'Search for doctors near you, review clinic details and check available appointment times for your preferred date on ClinicGrid.',
  }],
])

// Only fixed public copy enters the head. Never include search terms or account data.
export function pageHead(path, image) {
  const route = path.replace(/\/+$/, '') || '/'
  const page = pages.get(route)
  if (!page) return '<title data-seo>ClinicGrid</title><meta data-seo name="robots" content="noindex, nofollow">'
  const title = page.title.replaceAll('&', '&amp;')
  const url = origin + route
  const schema = { '@context': 'https://schema.org', '@type': route === '/' ? 'WebSite' : 'CollectionPage',
    name: route === '/' ? 'ClinicGrid' : page.title, url }
  return `<title data-seo>${title}</title>
    <meta data-seo name="description" content="${page.description}">
    <link data-seo rel="canonical" href="${url}">
    <meta data-seo property="og:type" content="website">
    <meta data-seo property="og:site_name" content="ClinicGrid">
    <meta data-seo property="og:title" content="${title}">
    <meta data-seo property="og:description" content="${page.description}">
    <meta data-seo property="og:url" content="${url}">
    <meta data-seo property="og:image" content="${origin}${image}">
    <meta data-seo name="twitter:card" content="summary_large_image">
    <script data-seo type="application/ld+json">${JSON.stringify(schema)}</script>`
}
