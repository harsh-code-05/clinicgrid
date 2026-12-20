import { useLayoutEffect } from 'react'
import { useLocation } from 'react-router-dom'
import { pageHead } from './seo.js'
import heroImage from './assets/discovery/hero-consultation.png'

export default function RouteHead() {
  const { pathname } = useLocation()
  useLayoutEffect(() => {
    document.head.querySelectorAll('[data-seo]').forEach(tag => tag.remove())
    document.head.insertAdjacentHTML('beforeend', pageHead(pathname, heroImage))
  }, [pathname])
  return null
}
