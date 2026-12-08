import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import App from './App'

describe('App', () => {
  it('renders the F-01 baseline shell', () => {
    render(<App />)

    expect(
      screen.getByRole('heading', { name: 'F-01 baseline is ready' }),
    ).toBeInTheDocument()
  })
})
